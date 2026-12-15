// cpswitch2: Role-switch + iAP2 link layer (detect + SYN) for a CarPlay dongle on rooted Android.
//
// usage: cpswitch2 <ffs-dir> <seconds> [noswitch]
//
// After detect exchange, sends a proper iAP2 SYN packet and handles the dongle's SYN.
// Logs all traffic. Does NOT echo detect (avoids the infinite loop from v1).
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

// --- iAP2 link layer constants ---
static const uint8_t IAP2_MARKER[] = {0xff, 0x55, 0x02, 0x00, 0xee, 0x10};
#define LINK_START_HIGH 0xff
#define LINK_START_LOW  0x5a
#define HEADER_BYTES    9
#define CHECKSUM_BYTES  1
#define CONTROL_SYN     0x80
#define CONTROL_ACK     0x40
#define CONTROL_EAK     0x20
#define CONTROL_RST     0x10
#define INITIAL_SEQ     99

static uint8_t iap2_checksum(const uint8_t *data, int count) {
    int sum = 0;
    for (int i = 0; i < count; i++) sum += data[i];
    return (uint8_t)((-sum) & 0xff);
}

// Build a SYN packet with DiPlay-compatible parameters.
// Returns the frame length written to `out` (which must be >= 64 bytes).
static int build_syn_packet(uint8_t *out, int sequence, int ack_received) {
    // SynchronizationPayload: version 1, maxOutgoing 30, maxLength 0xFFFF,
    // retransmit 4000ms, ack timeout 500ms, maxRetransmit 4, maxAck 3,
    // sessions: [10,0,1], [11,2,1], [12,1,2]
    uint8_t payload[] = {
        0x01,       // version
        0x1e,       // maxOutgoing = 30
        0xff, 0xff, // maxLength = 65535
        0x0f, 0xa0, // retransmissionTimeout = 4000
        0x01, 0xf4, // acknowledgementTimeout = 500
        0x04,       // maxRetransmissions = 4
        0x03,       // maxAcknowledgements = 3
        0x0a, 0x00, 0x01, // session 10 (control), kind 0, version 1
        0x0b, 0x02, 0x01, // session 11 (EA), kind 2, version 1
        0x0c, 0x01, 0x02, // session 12 (file transfer), kind 1, version 2
    };
    int payload_len = sizeof(payload);
    int total = HEADER_BYTES + payload_len + CHECKSUM_BYTES;

    out[0] = LINK_START_HIGH;
    out[1] = LINK_START_LOW;
    out[2] = (total >> 8) & 0xff;
    out[3] = total & 0xff;
    out[4] = CONTROL_SYN;
    out[5] = sequence & 0xff;
    out[6] = ack_received & 0xff;
    out[7] = 0; // sessionId = 0 for SYN
    out[8] = iap2_checksum(out, 8);

    memcpy(out + HEADER_BYTES, payload, payload_len);
    out[HEADER_BYTES + payload_len] = iap2_checksum(payload, payload_len);

    return total;
}

// Build an ACK-only packet (no payload).
static int build_ack_packet(uint8_t *out, int sequence, int ack_received) {
    out[0] = LINK_START_HIGH;
    out[1] = LINK_START_LOW;
    out[2] = 0;
    out[3] = HEADER_BYTES;
    out[4] = CONTROL_ACK;
    out[5] = sequence & 0xff;
    out[6] = ack_received & 0xff;
    out[7] = 0;
    out[8] = iap2_checksum(out, 8);
    return HEADER_BYTES;
}

// Build a SYN+ACK packet (SYN payload + ACK flag).
static int build_syn_ack_packet(uint8_t *out, int sequence, int ack_received) {
    int len = build_syn_packet(out, sequence, ack_received);
    out[4] = CONTROL_SYN | CONTROL_ACK; // add ACK flag
    out[8] = iap2_checksum(out, 8); // recalculate header checksum
    return len;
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
static volatile int detect_received = 0;
static volatile int peer_syn_received = 0;
static volatile int link_ready = 0;
static int in_fd = -1;

// Protocol state
static int local_seq = INITIAL_SEQ;
static int last_received_in_order = 0;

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

// Parse an iAP2 frame header. Returns 1 if valid.
static int parse_header(const uint8_t *h, int *length, int *control, int *seq, int *ack, int *sid) {
    if (h[0] != LINK_START_HIGH || h[1] != LINK_START_LOW) return 0;
    // verify header checksum
    int sum = 0;
    for (int i = 0; i < HEADER_BYTES; i++) sum += h[i];
    if ((sum & 0xff) != 0) return 0;
    *length = (h[2] << 8) | h[3];
    *control = h[4];
    *seq = h[5];
    *ack = h[6];
    *sid = h[7];
    return 1;
}

static void decode_syn_payload(const uint8_t *p, int len) {
    if (len < 10) { LOG("  SYN payload too short (%d)", len); return; }
    LOG("  SYN version=%d maxOut=%d maxLen=%d retransmitMs=%d ackMs=%d maxRetransmit=%d maxAck=%d",
        p[0], p[1], (p[2]<<8)|p[3], (p[4]<<8)|p[5], (p[6]<<8)|p[7], p[8], p[9]);
    for (int off = 10; off + 3 <= len; off += 3)
        LOG("  SYN session id=%d kind=%d version=%d", p[off], p[off+1], p[off+2]);
}

static void *bulk_reader(void *unused) {
    (void)unused;
    char path[300];
    snprintf(path, sizeof(path), "%s/ep2", ffs);
    int fd = -1;
    while ((fd = open(path, O_RDWR)) < 0) usleep(50000);
    snprintf(path, sizeof(path), "%s/ep1", ffs);
    int in = open(path, O_RDWR);
    in_fd = in;
    LOG("bulk endpoints open out=%d in=%d", fd, in);

    uint8_t buf[16384];
    int buf_len = 0;

    for (;;) {
        int n = read(fd, buf + buf_len, sizeof(buf) - buf_len);
        if (n < 0) {
            if (errno == ESHUTDOWN || errno == EAGAIN) { usleep(50000); continue; }
            LOG("bulk read: %s", strerror(errno));
            usleep(200000);
            continue;
        }
        if (n == 0) { usleep(50000); continue; }
        buf_len += n;

        // Check for detect marker
        if (!detect_received && buf_len >= 6 && memcmp(buf, IAP2_MARKER, 6) == 0) {
            LOG("iAP2 <- dongle: detect marker received");
            detect_received = 1;
            // Don't echo! Instead, send SYN.
            uint8_t syn[64];
            int syn_len = build_syn_packet(syn, local_seq, last_received_in_order);
            hexdump("iAP2 -> dongle SYN", syn, syn_len);
            if (in >= 0) {
                int w = write(in, syn, syn_len);
                LOG("iAP2 -> dongle SYN write: %d%s", w, w < 0 ? strerror(errno) : "");
            }
            // Remove the 6 marker bytes from buffer
            memmove(buf, buf + 6, buf_len - 6);
            buf_len -= 6;
            continue;
        }

        // Try to parse iAP2 link frames
        while (buf_len >= HEADER_BYTES) {
            // Skip bytes until we find a frame start
            if (buf[0] != LINK_START_HIGH || buf[1] != LINK_START_LOW) {
                // Could be another detect marker or garbage
                if (buf_len >= 6 && memcmp(buf, IAP2_MARKER, 6) == 0) {
                    LOG("iAP2 <- dongle: detect marker (repeat, ignoring)");
                    memmove(buf, buf + 6, buf_len - 6);
                    buf_len -= 6;
                    continue;
                }
                LOG("iAP2 <- dongle: skipping byte %02x", buf[0]);
                memmove(buf, buf + 1, buf_len - 1);
                buf_len -= 1;
                continue;
            }

            int length, control, seq, ack_seq, sid;
            if (!parse_header(buf, &length, &control, &seq, &ack_seq, &sid)) {
                LOG("iAP2 <- dongle: bad header checksum, skipping");
                memmove(buf, buf + 1, buf_len - 1);
                buf_len -= 1;
                continue;
            }

            if (length > buf_len) break; // need more data

            hexdump("iAP2 <- dongle frame", buf, length);
            LOG("  header: len=%d ctrl=%02x seq=%d ack=%d sid=%d", length, control, seq, ack_seq, sid);

            if (control & CONTROL_RST) {
                LOG("  ** RESET from dongle **");
            }

            if (control & CONTROL_SYN) {
                LOG("  ** SYN from dongle **");
                if (length > HEADER_BYTES + CHECKSUM_BYTES)
                    decode_syn_payload(buf + HEADER_BYTES, length - HEADER_BYTES - CHECKSUM_BYTES);
                peer_syn_received = 1;
                last_received_in_order = seq;

                // Send just ACK (not SYN+ACK - our SYN was already sent and acknowledged)
                uint8_t resp[16];
                int resp_len = build_ack_packet(resp, local_seq, last_received_in_order);
                hexdump("iAP2 -> dongle ACK", resp, resp_len);
                if (in >= 0) {
                    int w = write(in, resp, resp_len);
                    LOG("iAP2 -> dongle ACK write: %d", w);
                }
            }

            if (control & CONTROL_ACK) {
                LOG("  ** ACK from dongle (ack=%d) **", ack_seq);
                if (peer_syn_received && !link_ready) {
                    link_ready = 1;
                    LOG("*** iAP2 LINK ESTABLISHED ***");
                }
            }

            if ((control & CONTROL_EAK) && length > HEADER_BYTES + CHECKSUM_BYTES) {
                LOG("  ** EAK from dongle **");
            }

            // Data frame: has a session payload
            if (sid != 0 && length > HEADER_BYTES + CHECKSUM_BYTES) {
                int payload_len = length - HEADER_BYTES - CHECKSUM_BYTES;
                LOG("  session %d payload (%d bytes):", sid, payload_len);
                hexdump("  payload", buf + HEADER_BYTES, payload_len);
                last_received_in_order = seq;

                // ACK data frames
                uint8_t ack_pkt[16];
                int ack_len = build_ack_packet(ack_pkt, local_seq, last_received_in_order);
                if (in >= 0) write(in, ack_pkt, ack_len);
                LOG("iAP2 -> dongle ACK (ack=%d)", last_received_in_order);
            }

            memmove(buf, buf + length, buf_len - length);
            buf_len -= length;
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
    if (argc < 3) { fprintf(stderr, "usage: cpswitch2 <ffs-dir> <seconds> [noswitch]\n"); return 2; }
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

    // Send detect marker before role switch
    pthread_t events, bulk;
    pthread_create(&events, NULL, ep0_events, NULL);
    pthread_create(&bulk, NULL, bulk_reader, NULL);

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

    // Wait for gadget to be enabled, then send detect
    for (int i = 0; i < 50 && !enabled; i++) usleep(100000);
    if (enabled && in_fd >= 0) {
        LOG("sending iAP2 detect marker");
        int w = write(in_fd, IAP2_MARKER, sizeof(IAP2_MARKER));
        LOG("iAP2 -> dongle detect write: %d", w);
    }

    // Main loop: periodically resend detect if not received, then resend SYN if needed
    for (int i = 0; i < seconds; i++) {
        sleep(1);

        if (!detect_received && enabled && in_fd >= 0 && i < 30) {
            // Resend detect every second for 30s
            write(in_fd, IAP2_MARKER, sizeof(IAP2_MARKER));
            LOG("iAP2 -> dongle detect resend #%d", i + 1);
        }

        if (detect_received && !peer_syn_received && i % 2 == 0 && in_fd >= 0) {
            // Resend SYN every 2s until peer answers
            uint8_t syn[64];
            int syn_len = build_syn_packet(syn, local_seq, last_received_in_order);
            write(in_fd, syn, syn_len);
            LOG("iAP2 -> dongle SYN resend");
        }

        if (i % 5 == 4) {
            read_file(ROLE);
            read_file("/sys/class/udc/" UDC_NAME "/state");
            LOG("status: detect=%d peer_syn=%d link_ready=%d", detect_received, peer_syn_received, link_ready);
        }
    }

    LOG("timeout; restoring host role");
    write_file(G3_UDC, "\n");
    write_file(ROLE, "host");
    return 0;
}
