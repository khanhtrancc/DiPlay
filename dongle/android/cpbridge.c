// cpbridge: USB gadget role-switch + TCP socket bridge for CarPlay dongle on rooted Android.
//
// usage: cpbridge <ffs-dir> <port> [noswitch]
//
// 1. Writes FunctionFS descriptors, sends 0x51 role switch, forces dwc3 to device mode
// 2. Listens on TCP <port> for one connection
// 3. Bridges: FunctionFS bulk OUT (dongle→) → TCP send, TCP recv → FunctionFS bulk IN (→dongle)
// 4. DiPlay connects to localhost:<port> and runs its full iAP2/MFi/CarPlay stack
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/usb/ch9.h>
#include <linux/usb/functionfs.h>
#include <linux/usbdevice_fs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define ROLE "/sys/class/usb_role/a600000.ssusb-role-switch/role"
#define G1_UDC "/config/usb_gadget/g1/UDC"
#define CP_UDC "/config/usb_gadget/g2/UDC"
#define UDC_NAME "a600000.dwc3"

static struct timespec start;
static char ffs_dir[256];
static volatile int running = 1;

static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (t.tv_sec - start.tv_sec) + (t.tv_nsec - start.tv_nsec) / 1e9;
}

#define LOG(...) do { printf("[%8.3f] ", now()); printf(__VA_ARGS__); printf("\n"); fflush(stdout); } while (0)

static void hexdump(const char *tag, const uint8_t *data, int length) {
    char line[3 * 64 + 1];
    for (int offset = 0; offset < length; offset += 64) {
        int n = length - offset < 64 ? length - offset : 64, p = 0;
        for (int i = 0; i < n; i++) p += sprintf(line + p, "%02x", data[offset + i]);
        LOG("%s +%d: %s", tag, offset, line);
    }
}

static int write_file(const char *path, const char *value) {
    int fd = open(path, O_WRONLY);
    if (fd < 0) { LOG("open %s: %s", path, strerror(errno)); return -1; }
    int result = write(fd, value, strlen(value));
    if (result < 0) LOG("write %s <- '%s': %s", path, value, strerror(errno));
    else LOG("wrote %s <- '%s'", path, value);
    close(fd);
    return result;
}

static void read_file(const char *path) {
    char buffer[128] = {0};
    int fd = open(path, O_RDONLY);
    if (fd < 0) return;
    int n = read(fd, buffer, sizeof(buffer) - 1);
    close(fd);
    if (n > 0 && buffer[n - 1] == '\n') buffer[n - 1] = 0;
    LOG("%s = '%s'", path, buffer);
}

// --- FunctionFS descriptors ---
struct __attribute__((packed)) ffs_descriptors {
    struct usb_functionfs_descs_head_v2 header;
    __le32 fs_count, hs_count;
    struct {
        struct usb_interface_descriptor intf;
        struct usb_endpoint_descriptor_no_audio in, out;
    } __attribute__((packed)) fs, hs;
};

struct __attribute__((packed)) ffs_strings {
    struct usb_functionfs_strings_head header;
    struct { __le16 code; char text[sizeof("iAP Interface")]; } __attribute__((packed)) lang;
};

static void fill(typeof(((struct ffs_descriptors *)0)->fs) *set, int packet) {
    set->intf = (struct usb_interface_descriptor){
        .bLength = sizeof(set->intf), .bDescriptorType = USB_DT_INTERFACE,
        .bNumEndpoints = 2, .bInterfaceClass = 0xff, .bInterfaceSubClass = 0xf0,
        .bInterfaceProtocol = 0x00, .iInterface = 1,
    };
    set->in = (struct usb_endpoint_descriptor_no_audio){
        .bLength = USB_DT_ENDPOINT_SIZE, .bDescriptorType = USB_DT_ENDPOINT,
        .bEndpointAddress = 1 | USB_DIR_IN, .bmAttributes = USB_ENDPOINT_XFER_BULK, .wMaxPacketSize = packet,
    };
    set->out = (struct usb_endpoint_descriptor_no_audio){
        .bLength = USB_DT_ENDPOINT_SIZE, .bDescriptorType = USB_DT_ENDPOINT,
        .bEndpointAddress = 2 | USB_DIR_OUT, .bmAttributes = USB_ENDPOINT_XFER_BULK, .wMaxPacketSize = packet,
    };
}

static int ep0_fd = -1;
static volatile int enabled = 0;

static char ncm_name[32];

static void shell(const char *format) {
    char command[256];
    snprintf(command, sizeof(command), format, ncm_name);
    int result = system(command);
    LOG("%s -> %d", command, result);
}

// The kernel drops the static address when the dongle brings the NCM link up, so put it back.
static void ensure_ncm_address(void) {
    if (!ncm_name[0]) return;
    char line[128];
    FILE *file = fopen("/proc/net/if_inet6", "r");
    if (!file) return;
    int present = 0;
    while (fgets(line, sizeof(line), file))
        if (!strncmp(line, "fe800000000000000000000000000002 ", 33) && strstr(line, ncm_name)) present = 1;
    fclose(file);
    if (!present) shell("ip -6 addr add fe80::2/64 dev %s nodad");
}

static void route_rule(const char *verb) {
    char command[160];
    snprintf(command, sizeof(command), "ip -6 rule %s oif %s lookup %u pref 9000", verb, ncm_name, 1000 + if_nametoindex(ncm_name));
    int result = system(command);
    LOG("%s -> %d", command, result);
}

// Android's policy routing ends in "unreachable" and never reaches the main table for an interface
// netd does not manage. netd files the link-local route of usb0 in table 1000+ifindex; point replies there.
static void configure_ncm_interface(void) {
    int fd = open("/config/usb_gadget/g2/functions/ncm.cp/ifname", O_RDONLY);
    int n = fd < 0 ? -1 : read(fd, ncm_name, sizeof(ncm_name) - 1);
    if (fd >= 0) close(fd);
    if (n <= 1) { LOG("no NCM interface name"); return; }
    ncm_name[strcspn(ncm_name, "\n")] = 0;
    shell("ip link set %s up");
    // Packet capture for debugging; ends by itself. Off by default so the in-app build does not
    // spam /data/local/tmp; set CPBRIDGE_PCAP=1 to turn it on.
    if (getenv("CPBRIDGE_PCAP"))
        shell("timeout 40 tcpdump -i %s -n -U -w /data/local/tmp/cp.pcap >/dev/null 2>&1 &");
    usleep(200000);
    shell("echo 1 > /proc/sys/net/ipv6/conf/%s/keep_addr_on_down");
    ensure_ncm_address();
    route_rule("add");
    shell("ip -6 addr show dev %s");
}

static void *ep0_events(void *unused) {
    (void)unused;
    struct usb_functionfs_event events[4];
    static const char *names[] = {"BIND", "UNBIND", "ENABLE", "DISABLE", "SETUP", "SUSPEND", "RESUME"};
    for (;;) {
        int n = read(ep0_fd, events, sizeof(events));
        if (n <= 0) { LOG("ep0 read: %s", strerror(errno)); return NULL; }
        for (int i = 0; i < n / (int)sizeof(events[0]); i++) {
            struct usb_functionfs_event *event = &events[i];
            LOG("ep0 event %s", event->type < 7 ? names[event->type] : "?");
            if (event->type == FUNCTIONFS_ENABLE) {
                enabled = 1;
                configure_ncm_interface();
            }
            if (event->type == FUNCTIONFS_DISABLE || event->type == FUNCTIONFS_UNBIND) { enabled = 0; running = 0; }
            if (event->type == FUNCTIONFS_SETUP) {
                struct usb_ctrlrequest *setup = &event->u.setup;
                LOG("  setup type=%02x req=%02x value=%04x index=%04x len=%d",
                    setup->bRequestType, setup->bRequest, setup->wValue, setup->wIndex, setup->wLength);
                if (setup->bRequestType & USB_DIR_IN) {
                    uint8_t zero[64] = {0};
                    write(ep0_fd, zero, setup->wLength < 64 ? setup->wLength : 64);
                } else {
                    uint8_t data[512];
                    read(ep0_fd, data, setup->wLength < 512 ? setup->wLength : 512);
                }
            }
        }
    }
}

// Bridge thread: FunctionFS bulk OUT → TCP socket (dongle → DiPlay)
struct bridge_args { int usb_fd; int sock_fd; const char *label; };

static void *bridge_usb_to_tcp(void *arg) {
    struct bridge_args *a = (struct bridge_args *)arg;
    uint8_t buf[16384];
    long total = 0;
    while (running) {
        int n = read(a->usb_fd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == ESHUTDOWN || errno == EAGAIN || errno == EINTR) { usleep(10000); continue; }
            LOG("%s: USB read error: %s", a->label, strerror(errno));
            break;
        }
        if (n == 0) { usleep(10000); continue; }
        total += n;
        if (total <= 4096) hexdump(a->label, buf, n > 128 ? 128 : n);
        int sent = 0;
        while (sent < n) {
            int w = send(a->sock_fd, buf + sent, n - sent, 0);
            if (w <= 0) { LOG("%s: TCP send error: %s", a->label, strerror(errno)); running = 0; goto done; }
            sent += w;
        }
    }
done:
    LOG("%s: stopped (total %ld bytes)", a->label, total);
    running = 0;
    return NULL;
}

// Bridge thread: TCP socket → FunctionFS bulk IN (DiPlay → dongle)
static void *bridge_tcp_to_usb(void *arg) {
    struct bridge_args *a = (struct bridge_args *)arg;
    uint8_t buf[16384];
    long total = 0;
    while (running) {
        int n = recv(a->sock_fd, buf, sizeof(buf), 0);
        if (n <= 0) {
            if (n == 0) LOG("%s: TCP closed", a->label);
            else LOG("%s: TCP recv error: %s", a->label, strerror(errno));
            break;
        }
        total += n;
        if (total <= 4096) hexdump(a->label, buf, n > 128 ? 128 : n);
        int sent = 0;
        while (sent < n && running) {
            int w = write(a->usb_fd, buf + sent, n - sent);
            if (w < 0) {
                if (errno == ESHUTDOWN || errno == EAGAIN || errno == EINTR) { usleep(10000); continue; }
                LOG("%s: USB write error: %s", a->label, strerror(errno));
                running = 0;
                goto done;
            }
            sent += w;
        }
    }
done:
    LOG("%s: stopped (total %ld bytes)", a->label, total);
    running = 0;
    return NULL;
}

static int send_role_switch(void) {
    DIR *bus = opendir("/dev/bus/usb");
    if (!bus) { LOG("no /dev/bus/usb"); return -1; }
    struct dirent *b;
    while ((b = readdir(bus))) {
        if (b->d_name[0] == '.') continue;
        char dirpath[300];
        snprintf(dirpath, sizeof(dirpath), "/dev/bus/usb/%s", b->d_name);
        DIR *dir = opendir(dirpath);
        struct dirent *d;
        while (dir && (d = readdir(dir))) {
            if (d->d_name[0] == '.') continue;
            char path[600];
            snprintf(path, sizeof(path), "%s/%s", dirpath, d->d_name);
            int fd = open(path, O_RDWR);
            if (fd < 0) continue;
            uint8_t descriptor[18];
            if (read(fd, descriptor, 18) == 18 && descriptor[8] == 0xac && descriptor[9] == 0x05) {
                struct usbdevfs_ctrltransfer transfer = {
                    .bRequestType = 0x40, .bRequest = 0x51, .wValue = 1, .wIndex = 0, .wLength = 0,
                    .timeout = 1000, .data = NULL,
                };
                int result = ioctl(fd, USBDEVFS_CONTROL, &transfer);
                LOG("0x51 role switch to %s -> %d %s", path, result, result < 0 ? strerror(errno) : "");
                close(fd);
                closedir(dir);
                closedir(bus);
                return result;
            }
            close(fd);
        }
        if (dir) closedir(dir);
    }
    closedir(bus);
    LOG("no Apple device found on /dev/bus/usb");
    return -1;
}

static void cleanup(void) {
    LOG("cleanup: restoring host role");
    if (ncm_name[0]) route_rule("del");
    write_file(CP_UDC, "\n");
    write_file(ROLE, "host");
}

static void sighandler(int sig) {
    (void)sig;
    running = 0;
}

int main(int argc, char **argv) {
    clock_gettime(CLOCK_MONOTONIC, &start);
    if (argc < 3) { fprintf(stderr, "usage: cpbridge <ffs-dir> <port> [noswitch]\n"); return 2; }
    snprintf(ffs_dir, sizeof(ffs_dir), "%s", argv[1]);
    int port = atoi(argv[2]);
    int do_switch = !(argc > 3 && strcmp(argv[3], "noswitch") == 0);

    signal(SIGINT, sighandler);
    signal(SIGTERM, sighandler);

    // 1. Write FunctionFS descriptors
    char path[300];
    snprintf(path, sizeof(path), "%s/ep0", ffs_dir);
    ep0_fd = open(path, O_RDWR);
    if (ep0_fd < 0) { LOG("open %s: %s", path, strerror(errno)); return 1; }

    struct ffs_descriptors descriptors = {
        .header = {
            .magic = FUNCTIONFS_DESCRIPTORS_MAGIC_V2, .length = sizeof(descriptors),
            .flags = FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC,
        },
        .fs_count = 3, .hs_count = 3,
    };
    fill(&descriptors.fs, 64);
    fill(&descriptors.hs, 512);
    if (write(ep0_fd, &descriptors, sizeof(descriptors)) < 0) { LOG("descriptors: %s", strerror(errno)); return 1; }
    struct ffs_strings strings = {
        .header = { .magic = FUNCTIONFS_STRINGS_MAGIC, .length = sizeof(strings), .str_count = 1, .lang_count = 1 },
        .lang = { .code = 0x0409, .text = "iAP Interface" },
    };
    if (write(ep0_fd, &strings, sizeof(strings)) < 0) { LOG("strings: %s", strerror(errno)); return 1; }
    LOG("iAP2 FunctionFS ready");

    // Start ep0 event handler
    pthread_t events_thread;
    pthread_create(&events_thread, NULL, ep0_events, NULL);

    // 2. Listen on TCP FIRST so DiPlay can connect before role switch
    int server_fd = socket(AF_INET, SOCK_STREAM, 0);
    int opt = 1;
    setsockopt(server_fd, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    struct sockaddr_in addr = { .sin_family = AF_INET, .sin_port = htons(port), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    if (bind(server_fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        LOG("bind port %d: %s", port, strerror(errno));
        return 1;
    }
    listen(server_fd, 1);
    LOG("listening on localhost:%d — start DiPlay activity now, then press enter or wait 5s", port);

    // Accept DiPlay connection BEFORE role switch
    int client_fd = accept(server_fd, NULL, NULL);
    if (client_fd < 0) { LOG("accept: %s", strerror(errno)); return 1; }
    int tcp_nodelay = 1;
    setsockopt(client_fd, IPPROTO_TCP, TCP_NODELAY, &tcp_nodelay, sizeof(tcp_nodelay));
    LOG("DiPlay connected (fd=%d)", client_fd);
    close(server_fd);

    // 3. Now do role switch — dongle becomes host, we become device
    read_file(ROLE);
    if (do_switch) {
        send_role_switch();
        write_file(G1_UDC, "\n");
        write_file(ROLE, "device");
        usleep(300000);
        read_file(ROLE);
    }
    write_file(CP_UDC, UDC_NAME);
    read_file(CP_UDC);

    // Wait for gadget to be enabled by dongle
    for (int i = 0; i < 100 && !enabled && running; i++) usleep(100000);
    if (!enabled) { LOG("gadget not enabled by dongle"); cleanup(); return 1; }
    LOG("gadget enabled by dongle");

    // 4. Open bulk endpoints
    snprintf(path, sizeof(path), "%s/ep2", ffs_dir);
    int out_fd = open(path, O_RDWR);
    snprintf(path, sizeof(path), "%s/ep1", ffs_dir);
    int in_fd = open(path, O_RDWR);
    if (out_fd < 0 || in_fd < 0) { LOG("failed to open bulk endpoints"); cleanup(); return 1; }
    LOG("bulk endpoints open: out=%d in=%d", out_fd, in_fd);

    // 5. Start bridge immediately — dongle data flows to DiPlay right away
    struct bridge_args usb_to_tcp = { .usb_fd = out_fd, .sock_fd = client_fd, .label = "dongle->DiPlay" };
    struct bridge_args tcp_to_usb = { .usb_fd = in_fd, .sock_fd = client_fd, .label = "DiPlay->dongle" };
    pthread_t t1, t2;
    pthread_create(&t1, NULL, bridge_usb_to_tcp, &usb_to_tcp);
    pthread_create(&t2, NULL, bridge_tcp_to_usb, &tcp_to_usb);

    LOG("bridge running");

    // Wait until bridge ends or signal
    int ticks = 0;
    while (running) {
        usleep(200000);
        ensure_ncm_address();
        if (++ticks % 25 == 0) {
            read_file(ROLE);
            read_file("/sys/class/udc/" UDC_NAME "/state");
        }
    }

    LOG("bridge stopping");
    close(client_fd);
    close(in_fd);
    close(out_fd);

    cleanup();
    return 0;
}
