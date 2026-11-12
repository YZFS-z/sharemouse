/*
 * sm_uhid - 通过 /dev/uhid 在被控手机内核里创建一个「真正」的蓝牙游戏手柄。
 *
 * 走的是 Android 蓝牙 HID Host 的同一条内核通路：hid-core -> /dev/input/eventN
 * -> EventHub/InputReader。游戏看到的是 InputDevice(SOURCE_GAMEPAD, deviceId != 0)，
 * 不是 sendevent 合成触摸，也不是 deviceId=0 的 KeyEvent。
 *
 * stdin 文本协议（每行一条，整数）：
 *   S <lx> <ly> <rx> <ry> <lt> <rt> <btnMask> <hat>
 *      摇杆 -32768..32767（中位 0）；扳机 0..255；btnMask 16 位；hat 0=中 1..8=方向
 *   Q  退出并销毁设备
 * 无输入时按 16ms 重发当前状态（保活，也保证摇杆不回中）。
 *
 * --demo：不用 stdin，自动演示「按 A / 推左摇杆」，8 秒后退出，用于真机自测。
 */
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uhid.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

/* 标准 HID Game Pad：6 个 8bit 轴 + 16 按钮 + 1 个 hat，report id 1，共 10 字节 */
static const unsigned char rdesc[] = {
    0x05, 0x01,                    /* Usage Page (Generic Desktop)          */
    0x09, 0x05,                    /* Usage (Game Pad)                      */
    0xA1, 0x01,                    /* Collection (Application)              */
    0x85, 0x01,                    /*   Report ID (1)                       */
    0x05, 0x01,                    /*   Usage Page (Generic Desktop)        */
    0x09, 0x30,                    /*   Usage (X)      左摇杆 X             */
    0x09, 0x31,                    /*   Usage (Y)      左摇杆 Y             */
    0x09, 0x32,                    /*   Usage (Z)      右摇杆 X             */
    0x09, 0x35,                    /*   Usage (Rz)     右摇杆 Y             */
    0x09, 0x33,                    /*   Usage (Rx)     LT                   */
    0x09, 0x34,                    /*   Usage (Ry)     RT                   */
    0x15, 0x00,                    /*   Logical Minimum (0)                 */
    0x26, 0xFF, 0x00,              /*   Logical Maximum (255)               */
    0x75, 0x08,                    /*   Report Size (8)                     */
    0x95, 0x06,                    /*   Report Count (6)                    */
    0x81, 0x02,                    /*   Input (Data,Var,Abs)                */
    0x05, 0x09,                    /*   Usage Page (Button)                 */
    0x19, 0x01,                    /*   Usage Minimum (1)                   */
    0x29, 0x10,                    /*   Usage Maximum (16)                  */
    0x15, 0x00,                    /*   Logical Minimum (0)                 */
    0x25, 0x01,                    /*   Logical Maximum (1)                 */
    0x75, 0x01,                    /*   Report Size (1)                     */
    0x95, 0x10,                    /*   Report Count (16)                   */
    0x81, 0x02,                    /*   Input (Data,Var,Abs)                */
    0x05, 0x01,                    /*   Usage Page (Generic Desktop)        */
    0x09, 0x39,                    /*   Usage (Hat switch)                  */
    0x15, 0x01,                    /*   Logical Minimum (1)                 */
    0x25, 0x08,                    /*   Logical Maximum (8)                 */
    0x35, 0x00,                    /*   Physical Minimum (0)                */
    0x46, 0x3B, 0x01,              /*   Physical Maximum (315)              */
    0x75, 0x04,                    /*   Report Size (4)                     */
    0x95, 0x01,                    /*   Report Count (1)                    */
    0x81, 0x42,                    /*   Input (Data,Var,Abs,Null State)     */
    0xC0                           /* End Collection                        */
};

#define REPORT_LEN 10
/* VID/PID 故意避开 /system/usr/keylayout/Vendor_045e_Product_*.kl。
   Xbox 专用 kl 只映射了 A/B/X/Y/L1/R1 六个键，且扳机走 ABS_GAS/BRAKE；
   用 0x02ff 让系统退回 Generic.kl，可拿到全部 15 个 BUTTON_* + 8 个轴 + HAT。 */
#define PAD_VENDOR  0x045e
#define PAD_PRODUCT 0x02ff

typedef struct {
    int lx, ly, rx, ry;    /* -32768..32767 */
    int lt, rt;            /* 0..255        */
    unsigned btn;          /* 16 bit        */
    int hat;               /* 0..8          */
} State;

static int ufd = -1;
static volatile int running = 1;
static State state;

static int write_event(const struct uhid_event *ev) {
    ssize_t n = write(ufd, ev, sizeof(*ev));
    if (n < 0) {
        fprintf(stderr, "SMUHID write(type=%u) failed: %s\n", ev->type, strerror(errno));
        return -1;
    }
    return 0;
}

static int create_device(int id) {
    struct uhid_event ev;
    char name[128], phys[64], uniq[64];
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_CREATE2;
    snprintf(name, sizeof(name), "ShareMouse Gamepad %d", id);
    snprintf(phys, sizeof(phys), "sharemouse/uhid/%d", id);
    snprintf(uniq, sizeof(uniq), "SM-UHID-%04d", id);
    strncpy((char *)ev.u.create2.name, name, sizeof(ev.u.create2.name) - 1);
    strncpy((char *)ev.u.create2.phys, phys, sizeof(ev.u.create2.phys) - 1);
    strncpy((char *)ev.u.create2.uniq, uniq, sizeof(ev.u.create2.uniq) - 1);
    ev.u.create2.rd_size = sizeof(rdesc);
    memcpy(ev.u.create2.rd_data, rdesc, sizeof(rdesc));
    ev.u.create2.bus = BUS_BLUETOOTH;
    ev.u.create2.vendor = PAD_VENDOR;
    ev.u.create2.product = PAD_PRODUCT;
    ev.u.create2.version = 0x0100;
    ev.u.create2.country = 0;
    return write_event(&ev);
}

static void destroy_device(void) {
    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_DESTROY;
    write_event(&ev);
}

static unsigned char axis8(int v) {
    int x = 128 + (v >> 8);
    if (x < 0) x = 0;
    if (x > 255) x = 255;
    return (unsigned char)x;
}

static int send_report(void) {
    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_INPUT2;
    unsigned char *d = ev.u.input2.data;
    d[0] = 0x01;                 /* report id */
    d[1] = axis8(state.lx);
    d[2] = axis8(state.ly);
    d[3] = axis8(state.rx);
    d[4] = axis8(state.ry);
    d[5] = (unsigned char)(state.lt & 0xFF);
    d[6] = (unsigned char)(state.rt & 0xFF);
    d[7] = (unsigned char)(state.btn & 0xFF);
    d[8] = (unsigned char)((state.btn >> 8) & 0xFF);
    /* hat 的 logical range 是 1..8；0xF 是 HID 约定的 null state（十字键回中） */
    d[9] = (unsigned char)((state.hat >= 1 && state.hat <= 8)
                           ? (state.hat & 0x0F) : 0x0F);
    ev.u.input2.size = REPORT_LEN;
    return write_event(&ev);
}

/* 内核会往 /dev/uhid 回 START / OPEN / CLOSE / GET_REPORT 等事件，必须读走，
   否则队列满会把设备挂住。 */
static void *reader_thread(void *unused) {
    (void)unused;
    struct uhid_event ev;
    while (running) {
        ssize_t n = read(ufd, &ev, sizeof(ev));
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;
        if (ev.type == UHID_START || ev.type == UHID_OPEN)
            fprintf(stderr, "SMUHID kernel ready (type=%u)\n", ev.type);
        if (ev.type == UHID_GET_REPORT) {
            struct uhid_event r;
            memset(&r, 0, sizeof(r));
            r.type = UHID_GET_REPORT_REPLY;
            r.u.get_report_reply.id = ev.u.get_report.id;
            r.u.get_report_reply.err = 0;
            r.u.get_report_reply.size = 0;
            write_event(&r);
        }
    }
    return NULL;
}

static void parse_line(char *line) {
    if (line[0] == 'Q' || line[0] == 'q') { running = 0; return; }
    if (line[0] != 'S' && line[0] != 's') return;
    int lx, ly, rx, ry, lt, rt, bm, hat;
    if (sscanf(line + 1, "%d %d %d %d %d %d %d %d",
               &lx, &ly, &rx, &ry, &lt, &rt, &bm, &hat) == 8) {
        state.lx = lx; state.ly = ly; state.rx = rx; state.ry = ry;
        state.lt = lt; state.rt = rt; state.btn = (unsigned)bm; state.hat = hat;
    }
}

int main(int argc, char **argv) {
    int demo = 0, id = 1;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--demo") == 0) demo = 1;
        else if (strcmp(argv[i], "--id") == 0 && i + 1 < argc) id = atoi(argv[++i]);
    }

    ufd = open("/dev/uhid", O_RDWR | O_CLOEXEC);
    if (ufd < 0) {
        fprintf(stderr, "SMUHID open /dev/uhid failed: %s\n", strerror(errno));
        return 2;
    }
    if (create_device(id) < 0) { close(ufd); return 3; }
    fprintf(stderr, "SMUHID created: ShareMouse Gamepad %d\n", id);

    pthread_t tid;
    pthread_create(&tid, NULL, reader_thread, NULL);

    /* 等内核完成 hid_add_device，再发第一帧 */
    usleep(120000);

    char line[512];
    size_t len = 0;
    long tick = 0;
    while (running) {
        if (demo) {
            /* 每 40 帧(~640ms) 切一次：按 A / 松开 / 左摇杆满左 / 回中 */
            switch ((tick / 40) % 4) {
                case 0: memset(&state, 0, sizeof(state)); state.btn = 0x01; break;
                case 1: memset(&state, 0, sizeof(state)); break;
                case 2: memset(&state, 0, sizeof(state)); state.lx = -32768; break;
                default: memset(&state, 0, sizeof(state)); break;
            }
            tick++;
            if (tick > 40 * 12) running = 0;   /* 约 8 秒 */
        } else {
            struct pollfd pfd = { .fd = 0, .events = POLLIN, .revents = 0 };
            int pr = poll(&pfd, 1, 0);
            if (pr > 0 && (pfd.revents & POLLIN)) {
                ssize_t n = read(0, line + len, sizeof(line) - 1 - len);
                if (n <= 0) { running = 0; break; }
                len += (size_t)n;
                line[len] = 0;
                char *nl;
                while ((nl = strchr(line, '\n')) != NULL) {
                    *nl = 0;
                    parse_line(line);
                    size_t rest = strlen(nl + 1);
                    memmove(line, nl + 1, rest + 1);
                    len = rest;
                }
            } else if (pr < 0 && errno != EINTR) {
                running = 0; break;
            }
        }
        if (send_report() < 0) { running = 0; break; }
        usleep(16000);
    }

    destroy_device();
    running = 0;
    close(ufd);
    fprintf(stderr, "SMUHID destroyed\n");
    return 0;
}
