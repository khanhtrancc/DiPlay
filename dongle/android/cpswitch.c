// Role-switch experiment for an Apple-emulating CarPlay dongle on a rooted Android phone.
//
// usage: cpswitch <ffs-dir> <seconds> [noswitch]
//   1. writes iAP2 FunctionFS descriptors to <ffs-dir>/ep0 (gadget must already be set up, unbound)
//   2. sends Apple vendor request 0x51 (device -> host mode) to the 05ac device on /dev/bus/usb
//   3. unbinds g1, forces the dwc3 role switch to "device", binds g3
//   4. logs every ep0 event and every byte the dongle writes to the iAP2 bulk OUT endpoint
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/usb/ch9.h>
#include <linux/usb/functionfs.h>
#include <linux/usbdevice_fs.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#define ROLE "/sys/class/usb_role/a600000.ssusb-role-switch/role"
#define G1_UDC "/config/usb_gadget/g1/UDC"
#define G3_UDC "/config/usb_gadget/g3/UDC"
#define UDC_NAME "a600000.dwc3"

static struct timespec start;
static char ffs[256];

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
static volatile int enabled = 0, received = 0;
static int in_fd = -1;

// The accessory starts iAP2: send the detect marker on bulk IN until the dongle answers.
static void *detect_sender(void *unused) {
    (void)unused;
    static const uint8_t detect[] = {0xff, 0x55, 0x02, 0x00, 0xee, 0x10};
    for (int attempt = 0; attempt < 60 && !received; attempt++) {
        if (enabled && in_fd >= 0) {
            int w = write(in_fd, detect, sizeof(detect));
            LOG("iAP2 -> dongle detect #%d (%d%s%s)", attempt, w, w < 0 ? " " : "", w < 0 ? strerror(errno) : "");
        }
        usleep(500000);
    }
    return NULL;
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
            if (event->type == FUNCTIONFS_ENABLE) enabled = 1;
            if (event->type == FUNCTIONFS_DISABLE || event->type == FUNCTIONFS_UNBIND) enabled = 0;
            if (event->type == FUNCTIONFS_SETUP) {
                struct usb_ctrlrequest *setup = &event->u.setup;
                LOG("  setup type=%02x req=%02x value=%04x index=%04x len=%d",
                    setup->bRequestType, setup->bRequest, setup->wValue, setup->wIndex, setup->wLength);
                if (setup->bRequestType & USB_DIR_IN) {
                    uint8_t zero[64] = {0};
                    write(ep0_fd, zero, setup->wLength < 64 ? setup->wLength : 64);
                } else {
                    uint8_t data[512];
                    int got = read(ep0_fd, data, setup->wLength < 512 ? setup->wLength : 512);
                    if (got > 0) hexdump("  setup data", data, got);
                }
            }
        }
    }
}

static void *bulk_out(void *unused) {
    (void)unused;
    char path[300];
    snprintf(path, sizeof(path), "%s/ep2", ffs);
    int fd = -1;
    while ((fd = open(path, O_RDWR)) < 0) usleep(50000);
    snprintf(path, sizeof(path), "%s/ep1", ffs);
    int in = open(path, O_RDWR);
    in_fd = in;
    LOG("bulk endpoints open out=%d in=%d", fd, in);
    uint8_t data[16384];
    for (;;) {
        int n = read(fd, data, sizeof(data));
        if (n < 0) { if (errno == ESHUTDOWN || errno == EAGAIN) { usleep(50000); continue; } LOG("bulk read: %s", strerror(errno)); usleep(200000); continue; }
        received = 1;
        hexdump("iAP2 <- dongle", data, n);
        // Echo the iAP2 detect marker so the dongle continues to link synchronisation.
        static const uint8_t detect[] = {0xff, 0x55, 0x02, 0x00, 0xee, 0x10};
        if (n >= 6 && memcmp(data, detect, 6) == 0 && in >= 0) {
            int w = write(in, detect, sizeof(detect));
            LOG("iAP2 -> dongle detect echo (%d)", w);
        }
    }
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

int main(int argc, char **argv) {
    clock_gettime(CLOCK_MONOTONIC, &start);
    if (argc < 3) { fprintf(stderr, "usage: cpswitch <ffs-dir> <seconds> [noswitch]\n"); return 2; }
    snprintf(ffs, sizeof(ffs), "%s", argv[1]);
    int seconds = atoi(argv[2]);
    int do_switch = !(argc > 3 && strcmp(argv[3], "noswitch") == 0);

    char path[300];
    snprintf(path, sizeof(path), "%s/ep0", ffs);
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

    pthread_t events, bulk;
    pthread_create(&events, NULL, ep0_events, NULL);
    pthread_create(&bulk, NULL, bulk_out, NULL);
    pthread_t sender;
    pthread_create(&sender, NULL, detect_sender, NULL);

    read_file(ROLE);
    if (do_switch) {
        send_role_switch();
        write_file(G1_UDC, "\n");
        write_file(ROLE, "device");
        usleep(300000);
        read_file(ROLE);
    }
    write_file(G3_UDC, UDC_NAME);
    read_file(G3_UDC);

    for (int i = 0; i < seconds; i++) {
        sleep(1);
        if (i % 5 == 4) { read_file(ROLE); read_file("/sys/class/udc/" UDC_NAME "/state"); }
    }
    LOG("timeout; restoring host role");
    write_file(G3_UDC, "\n");
    write_file(ROLE, "host");
    return 0;
}
