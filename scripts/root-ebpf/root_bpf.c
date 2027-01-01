/* SPDX-License-Identifier: Apache-2.0
 * A small Android TC/eBPF redirect controller. No libbpf, tc executable, shell
 * expansion, packet logging or network download is used at runtime.
 */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/bpf.h>
#include <linux/if_ether.h>
#include <linux/netlink.h>
#include <linux/pkt_cls.h>
#include <linux/pkt_sched.h>
#include <linux/rtnetlink.h>
#include <net/if.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <unistd.h>

#define CAPTURE_MARK 0x01000000U
#define FILTER_HANDLE 0x59550001U
#define FILTER_PRIORITY 1U
#define MAX_INTERFACES 128U
#define FILTER_PARENT TC_H_MAKE(TC_H_CLSACT, TC_H_MIN_EGRESS)
#define STATE_NAME "bpf.state"
#define PROGRAM_NAME "yuyrtcap"

enum { FAILED = 1, UNSUPPORTED = 2, CONFLICT = 3, OWNERSHIP = 4 };
struct device { unsigned index; char name[IFNAMSIZ]; };
struct session {
    char boot[37];
    unsigned program, tun, count, mark;
    unsigned char tag[BPF_TAG_SIZE];
    char tun_name[IFNAMSIZ];
    struct device devices[MAX_INTERFACES];
};
struct request { struct nlmsghdr n; struct tcmsg t; unsigned char attrs[1024]; };
struct netlink { int fd; uint32_t sequence; };

static int valid_mark(unsigned mark) {
    return mark && !(mark & (mark - 1U));
}
static int configured_mark(unsigned *mark) {
    const char *value = getenv("YUY_ROOT_CAPTURE_MARK");
    *mark = CAPTURE_MARK;
    if (!value) return 0;
    if (!*value || strlen(value) > 10 || strspn(value, "0123456789") != strlen(value)) return -1;
    errno = 0;
    char *end; unsigned long long parsed = strtoull(value, &end, 10);
    if (errno || *end || parsed > UINT32_MAX || !valid_mark((unsigned)parsed)) return -1;
    *mark = (unsigned)parsed; return 0;
}

/* CI namespace diagnostics contain fixed operation names and errno only. */
static void diagnostic(const char *operation) {
#ifdef YUY_BPF_DIAGNOSTIC
    fprintf(stderr, "ROOT_BPF_DIAGNOSTIC operation=%s errno=%d\n", operation, errno);
#else
    (void)operation;
#endif
}

/* The instruction array is also exercised by the unprivileged host test.
 * Only the reserved mark is consumed. Non IPv4 marked traffic is dropped,
 * and unmarked traffic continues through any later administrator filters.
 */
#define INS(C,D,S,O,I) ((struct bpf_insn){ .code=(C), .dst_reg=(D), .src_reg=(S), .off=(O), .imm=(I) })
static size_t redirect_program(struct bpf_insn *p, unsigned target, unsigned mark) {
    const struct bpf_insn instructions[] = {
        INS(BPF_ALU64 | BPF_MOV | BPF_X, 6, 1, 0, 0),
        INS(BPF_LDX | BPF_W | BPF_MEM, 2, 6, offsetof(struct __sk_buff, mark), 0),
        INS(BPF_ALU | BPF_AND | BPF_K, 2, 0, 0, (int)mark),
        INS(BPF_JMP | BPF_JEQ | BPF_K, 2, 0, 11, 0),
        INS(BPF_LDX | BPF_W | BPF_MEM, 2, 6, offsetof(struct __sk_buff, protocol), 0),
        INS(BPF_JMP | BPF_JNE | BPF_K, 2, 0, 7, (int)htons(ETH_P_IP)),
        INS(BPF_LDX | BPF_W | BPF_MEM, 2, 6, offsetof(struct __sk_buff, mark), 0),
        INS(BPF_ALU | BPF_AND | BPF_K, 2, 0, 0, (int)~mark),
        INS(BPF_STX | BPF_W | BPF_MEM, 6, 2, offsetof(struct __sk_buff, mark), 0),
        INS(BPF_ALU64 | BPF_MOV | BPF_K, 1, 0, 0, (int)target),
        INS(BPF_ALU64 | BPF_MOV | BPF_K, 2, 0, 0, 0),
        INS(BPF_JMP | BPF_CALL, 0, 0, 0, BPF_FUNC_redirect),
        INS(BPF_JMP | BPF_EXIT, 0, 0, 0, 0),
        INS(BPF_ALU64 | BPF_MOV | BPF_K, 0, 0, 0, TC_ACT_SHOT),
        INS(BPF_JMP | BPF_EXIT, 0, 0, 0, 0),
        INS(BPF_ALU64 | BPF_MOV | BPF_K, 0, 0, 0, TC_ACT_UNSPEC),
        INS(BPF_JMP | BPF_EXIT, 0, 0, 0, 0),
    };
    memcpy(p, instructions, sizeof(instructions));
    return sizeof(instructions) / sizeof(instructions[0]);
}

static int bpf_call(enum bpf_cmd command, union bpf_attr *attr) {
    return (int)syscall(__NR_bpf, command, attr, sizeof(*attr));
}
static int load_program(unsigned target, unsigned mark, struct bpf_prog_info *info) {
    struct bpf_insn program[32];
    static const char license[] = "Apache";
    union bpf_attr attr;
    struct rlimit limit = { RLIM_INFINITY, RLIM_INFINITY };
    (void)setrlimit(RLIMIT_MEMLOCK, &limit);
    memset(&attr, 0, sizeof(attr));
    attr.prog_type = BPF_PROG_TYPE_SCHED_CLS;
    attr.insn_cnt = (uint32_t)redirect_program(program, target, mark);
    attr.insns = (uint64_t)(uintptr_t)program;
    attr.license = (uint64_t)(uintptr_t)license;
    memcpy(attr.prog_name, PROGRAM_NAME, sizeof(PROGRAM_NAME));
    int fd = bpf_call(BPF_PROG_LOAD, &attr);
    if (fd < 0) return -1;
    memset(info, 0, sizeof(*info));
    memset(&attr, 0, sizeof(attr));
    attr.info.bpf_fd = (uint32_t)fd;
    attr.info.info_len = sizeof(*info);
    attr.info.info = (uint64_t)(uintptr_t)info;
    if (bpf_call(BPF_OBJ_GET_INFO_BY_FD, &attr) != 0 || !info->id ||
        info->type != BPF_PROG_TYPE_SCHED_CLS ||
        strncmp(info->name, PROGRAM_NAME, BPF_OBJ_NAME_LEN) != 0) {
        close(fd); return -1;
    }
    return fd;
}

static int good_name(const char *name) {
    size_t n = strlen(name);
    if (n == 0 || n >= IFNAMSIZ) return 0;
    for (size_t i = 0; i < n; ++i) {
        char c = name[i];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.' || c == ':')) return 0;
    }
    return 1;
}
static int list_devices(struct session *s, const char *tun) {
    /* Capture only a reserved local-route hop. Enumerating physical links leaves
     * a gap when netd brings a new uplink up before the supervisor can verify it.
     * The firewall sends marked packets to lo and drops them on PREROUTING if
     * this classifier does not redirect them into the userspace TUN.
     */
    unsigned index = if_nametoindex("lo");
    if (!index || !strcmp(tun, "lo")) return -1;
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct ifreq req; memset(&req, 0, sizeof(req));
    memcpy(req.ifr_name, "lo", sizeof("lo"));
    int result = ioctl(fd, SIOCGIFFLAGS, &req); close(fd);
    if (result != 0 || (req.ifr_flags & (IFF_UP | IFF_LOOPBACK)) != (IFF_UP | IFF_LOOPBACK)) return -1;
    s->count = 1; s->devices[0].index = index;
    memcpy(s->devices[0].name, "lo", sizeof("lo"));
    return 0;
}
static int read_boot(char boot[37]) {
    int fd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    char value[38] = {0};
    ssize_t n = read(fd, value, sizeof(value)); close(fd);
    if (n != 37 || value[36] != '\n') return -1;
    for (unsigned i = 0; i < 36; ++i) {
        int dash = i == 8 || i == 13 || i == 18 || i == 23;
        if ((dash && value[i] != '-') || (!dash && !((value[i] >= '0' && value[i] <= '9') ||
             (value[i] >= 'a' && value[i] <= 'f')))) return -1;
    }
    memcpy(boot, value, 36); boot[36] = 0; return 0;
}
static int open_directory(const char *path) {
    if (path[0] != '/') return -1;
    int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    struct stat st;
    if (fd < 0) return -1;
    if (fstat(fd, &st) != 0 || !S_ISDIR(st.st_mode) || (st.st_mode & 0022)) { close(fd); return -1; }
    return fd;
}
static int write_state(int dir, const struct session *s) {
    /* Journal first, attach second. O_EXCL never replaces somebody else's journal. */
    int fd = openat(dir, STATE_NAME, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) return -1;
    FILE *f = fdopen(fd, "w");
    if (!f) { close(fd); return -1; }
    int ok = fprintf(f, "YUYBPF2 %s %u %u %s %u ", s->boot, s->program, s->tun, s->tun_name, s->count) > 0;
    for (unsigned i = 0; i < BPF_TAG_SIZE; ++i) if (fprintf(f, "%02x", s->tag[i]) != 2) ok = 0;
    if (fprintf(f, " %u\n", s->mark) <= 0) ok = 0;
    for (unsigned i = 0; i < s->count; ++i)
        if (fprintf(f, "%u %s\n", s->devices[i].index, s->devices[i].name) <= 0) ok = 0;
    if (fflush(f) != 0 || fsync(fd) != 0) ok = 0;
    if (fclose(f) != 0 || fsync(dir) != 0) ok = 0;
    return ok ? 0 : -1;
}
static int parse_state(FILE *f, struct session *s) {
    char magic[9] = {0}, tag[17] = {0}, extra;
    memset(s, 0, sizeof(*s));
    int ok = fscanf(f, "%8s %36s %u %u %15s %u %16s", magic, s->boot, &s->program, &s->tun, s->tun_name, &s->count, tag) == 7;
    int legacy = !strcmp(magic, "YUYBPF1");
    if (!ok || (!legacy && strcmp(magic, "YUYBPF2")) || !s->program || !s->tun || !good_name(s->tun_name) ||
        !s->count || s->count > MAX_INTERFACES || strlen(tag) != BPF_TAG_SIZE * 2 || strlen(s->boot) != 36) ok = 0;
    s->mark = CAPTURE_MARK;
    if (ok && !legacy) {
        char value[12]; unsigned long long parsed = 0;
        if (fscanf(f, "%11s", value) != 1 || !*value ||
            strspn(value, "0123456789") != strlen(value)) ok = 0;
        else {
            errno = 0; parsed = strtoull(value, NULL, 10);
            if (errno || parsed > UINT32_MAX || !valid_mark((unsigned)parsed)) ok = 0;
        }
        s->mark = (unsigned)parsed;
    }
    for (unsigned i = 0; ok && i < BPF_TAG_SIZE; ++i) {
        unsigned value; char part[3] = {tag[i * 2], tag[i * 2 + 1], 0};
        if (strspn(part, "0123456789abcdef") != 2 || sscanf(part, "%2x", &value) != 1) ok = 0;
        else s->tag[i] = (unsigned char)value;
    }
    for (unsigned i = 0; ok && i < s->count; ++i) {
        if (fscanf(f, "%u %15s", &s->devices[i].index, s->devices[i].name) != 2 ||
            !s->devices[i].index || !good_name(s->devices[i].name) ||
            (i && s->devices[i].index <= s->devices[i - 1].index)) ok = 0;
    }
    if (ok && fscanf(f, " %c", &extra) != EOF) ok = 0;
    if (ferror(f)) ok = 0;
    return ok ? 0 : -1;
}
static int read_state(int dir, struct session *s) {
    int fd = openat(dir, STATE_NAME, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    struct stat st;
    if (fd < 0) return errno == ENOENT ? 1 : -1;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_uid != 0 ||
        (st.st_mode & 0077) || st.st_size <= 0 || st.st_size > 16384) { close(fd); return -1; }
    FILE *f = fdopen(fd, "r");
    if (!f) { close(fd); return -1; }
    int result = parse_state(f, s); fclose(f); return result;
}

static int nl_open(struct netlink *nl) {
    memset(nl, 0, sizeof(*nl));
    nl->fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    if (nl->fd < 0) return -1;
    struct sockaddr_nl addr; memset(&addr, 0, sizeof(addr)); addr.nl_family = AF_NETLINK;
    struct timeval timeout = { 3, 0 };
    if (bind(nl->fd, (struct sockaddr *)&addr, sizeof(addr)) != 0 ||
        setsockopt(nl->fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) != 0) { close(nl->fd); return -1; }
    return 0;
}
static int attribute(struct request *r, unsigned short type, const void *data, size_t size) {
    size_t at = NLMSG_ALIGN(r->n.nlmsg_len), total = at + RTA_ALIGN(RTA_LENGTH(size));
    if (total > sizeof(*r)) return -1;
    struct rtattr *a = (struct rtattr *)((char *)r + at);
    a->rta_type = type; a->rta_len = (unsigned short)RTA_LENGTH(size);
    if (size) memcpy(RTA_DATA(a), data, size);
    memset((char *)a + a->rta_len, 0, RTA_ALIGN(a->rta_len) - a->rta_len);
    r->n.nlmsg_len = (uint32_t)total; return 0;
}
static void request_init(struct request *r, unsigned short type, unsigned short flags, unsigned device) {
    memset(r, 0, sizeof(*r)); r->n.nlmsg_len = NLMSG_LENGTH(sizeof(r->t));
    r->n.nlmsg_type = type; r->n.nlmsg_flags = NLM_F_REQUEST | flags;
    r->t.tcm_family = AF_UNSPEC; r->t.tcm_ifindex = (int)device;
}
typedef int (*message_callback)(struct nlmsghdr *, void *);
static int exchange(struct netlink *nl, struct request *r, message_callback callback, void *context) {
    struct sockaddr_nl kernel; memset(&kernel, 0, sizeof(kernel)); kernel.nl_family = AF_NETLINK;
    r->n.nlmsg_seq = ++nl->sequence;
    if (sendto(nl->fd, r, r->n.nlmsg_len, 0, (struct sockaddr *)&kernel, sizeof(kernel)) != (ssize_t)r->n.nlmsg_len) return -1;
    for (unsigned attempts = 0; attempts < 256; ++attempts) {
        unsigned char buffer[32768];
        struct sockaddr_nl sender; memset(&sender, 0, sizeof(sender));
        struct iovec io = { buffer, sizeof(buffer) };
        struct msghdr msg; memset(&msg, 0, sizeof(msg));
        msg.msg_name = &sender; msg.msg_namelen = sizeof(sender); msg.msg_iov = &io; msg.msg_iovlen = 1;
        ssize_t got; do { got = recvmsg(nl->fd, &msg, 0); } while (got < 0 && errno == EINTR);
        if (got <= 0 || (msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) || sender.nl_pid != 0) return -1;
        int remaining = (int)got;
        for (struct nlmsghdr *n = (struct nlmsghdr *)buffer;
             remaining >= (int)sizeof(*n) && n->nlmsg_len >= sizeof(*n) &&
             n->nlmsg_len <= (unsigned)remaining; n = NLMSG_NEXT(n, remaining)) {
            if (n->nlmsg_seq != nl->sequence) continue;
            if (n->nlmsg_flags & NLM_F_DUMP_INTR) return -1;
            if (n->nlmsg_type == NLMSG_ERROR) {
                if (n->nlmsg_len < NLMSG_LENGTH(sizeof(struct nlmsgerr))) return -1;
                int error = ((struct nlmsgerr *)NLMSG_DATA(n))->error;
                if (error) { errno = -error; return -1; }
                return 0;
            }
            if (n->nlmsg_type == NLMSG_DONE) {
                if (n->nlmsg_len >= NLMSG_LENGTH(sizeof(int)) && *(int *)NLMSG_DATA(n) != 0) return -1;
                return 0;
            }
            if (callback && callback(n, context) != 0) { diagnostic("netlink-message"); return -1; }
        }
        if (remaining) return -1;
    }
    return -1;
}
struct qdisc_query { unsigned device; int found; };
static int qdisc_message(struct nlmsghdr *n, void *context) {
    struct qdisc_query *q = context;
    if (n->nlmsg_type != RTM_NEWQDISC || n->nlmsg_len < NLMSG_LENGTH(sizeof(struct tcmsg))) return 0;
    struct tcmsg *t = NLMSG_DATA(n);
    if ((unsigned)t->tcm_ifindex != q->device || t->tcm_handle != TC_H_MAKE(TC_H_CLSACT, 0)) return 0;
    int length = (int)n->nlmsg_len - (int)NLMSG_LENGTH(sizeof(*t));
    struct rtattr *a = (struct rtattr *)((char *)t + NLMSG_ALIGN(sizeof(*t)));
    for (; RTA_OK(a, length); a = RTA_NEXT(a, length)) {
        if (a->rta_type == TCA_KIND && RTA_PAYLOAD(a) == sizeof("clsact") &&
            !memcmp(RTA_DATA(a), "clsact", sizeof("clsact"))) q->found = 1;
    }
    return length ? -1 : 0;
}
static int ensure_qdisc(struct netlink *nl, unsigned device) {
    struct request r; request_init(&r, RTM_NEWQDISC, NLM_F_ACK | NLM_F_CREATE | NLM_F_EXCL, device);
    r.t.tcm_handle = TC_H_MAKE(TC_H_CLSACT, 0); r.t.tcm_parent = TC_H_CLSACT;
    if (attribute(&r, TCA_KIND, "clsact", sizeof("clsact")) != 0) return -1;
    if (exchange(nl, &r, NULL, NULL) == 0) return 0;
    if (errno != EEXIST) return -1;
    request_init(&r, RTM_GETQDISC, NLM_F_DUMP, device);
    struct qdisc_query q = { device, 0 };
    if (exchange(nl, &r, qdisc_message, &q) != 0 || !q.found) return -1;
    return 0;
}
struct filter_query { unsigned device, expected_id, seen; int conflict; };
static int filter_message(struct nlmsghdr *n, void *context) {
    struct filter_query *q = context;
    if (n->nlmsg_type != RTM_NEWTFILTER || n->nlmsg_len < NLMSG_LENGTH(sizeof(struct tcmsg))) return 0;
    struct tcmsg *t = NLMSG_DATA(n);
    if ((unsigned)t->tcm_ifindex != q->device || t->tcm_parent != FILTER_PARENT) return 0;
    unsigned priority = TC_H_MAJ(t->tcm_info) >> 16, chain = 0, id = 0, flags = 0;
    int kind_ok = 0, options_ok = 0;
    int length = (int)n->nlmsg_len - (int)NLMSG_LENGTH(sizeof(*t));
    struct rtattr *a = (struct rtattr *)((char *)t + NLMSG_ALIGN(sizeof(*t)));
    for (; RTA_OK(a, length); a = RTA_NEXT(a, length)) {
        if (a->rta_type == TCA_KIND)
            kind_ok = RTA_PAYLOAD(a) == sizeof("bpf") && !memcmp(RTA_DATA(a), "bpf", sizeof("bpf"));
        else if (a->rta_type == TCA_CHAIN) {
            if (RTA_PAYLOAD(a) != sizeof(chain)) return -1;
            memcpy(&chain, RTA_DATA(a), sizeof(chain));
        } else if (a->rta_type == TCA_OPTIONS) {
            int nested = (int)RTA_PAYLOAD(a);
            struct rtattr *b = RTA_DATA(a);
            for (; RTA_OK(b, nested); b = RTA_NEXT(b, nested)) {
                if (b->rta_type == TCA_BPF_ID) {
                    if (RTA_PAYLOAD(b) != sizeof(id)) return -1;
                    memcpy(&id, RTA_DATA(b), sizeof(id));
                } else if (b->rta_type == TCA_BPF_FLAGS) {
                    if (RTA_PAYLOAD(b) != sizeof(flags)) return -1;
                    memcpy(&flags, RTA_DATA(b), sizeof(flags));
                }
            }
            if (nested) return -1;
            options_ok = 1;
        }
    }
    if (length) return -1;
    if (chain) return 0;
    /* RTM_GETTFILTER also emits the classifier's protocol/priority header.
     * cls_bpf dumps it with handle zero and no options, before the actual
     * filter objects. It carries no program and cannot classify a packet.
     * Still require the separate, fully identified owned object below. */
    if (!t->tcm_handle && kind_ok && !options_ok && !id && !flags) return 0;
    if (t->tcm_handle == FILTER_HANDLE && priority == FILTER_PRIORITY) {
        ++q->seen;
        if (!q->expected_id || !kind_ok || !options_ok || id != q->expected_id ||
            flags != TCA_BPF_FLAG_ACT_DIRECT || (t->tcm_info & 0xffffU) != htons(ETH_P_ALL)) q->conflict = 1;
    } else if (priority <= FILTER_PRIORITY) q->conflict = 1;
    return 0;
}
static int query_filter(struct netlink *nl, unsigned device, unsigned expected, unsigned *seen) {
    struct request r; request_init(&r, RTM_GETTFILTER, NLM_F_DUMP, device); r.t.tcm_parent = FILTER_PARENT;
    struct filter_query q = { device, expected, 0, 0 };
    if (exchange(nl, &r, filter_message, &q) != 0 || q.conflict || q.seen > 1) { diagnostic("query-filter"); return -1; }
    *seen = q.seen; return 0;
}
static int attach_filter(struct netlink *nl, unsigned device, int program) {
    struct request r; request_init(&r, RTM_NEWTFILTER, NLM_F_ACK | NLM_F_CREATE | NLM_F_EXCL, device);
    r.t.tcm_parent = FILTER_PARENT; r.t.tcm_handle = FILTER_HANDLE;
    r.t.tcm_info = (FILTER_PRIORITY << 16) | htons(ETH_P_ALL);
    uint32_t fd = (uint32_t)program, flags = TCA_BPF_FLAG_ACT_DIRECT;
    if (attribute(&r, TCA_KIND, "bpf", sizeof("bpf")) != 0) return -1;
    size_t start = NLMSG_ALIGN(r.n.nlmsg_len);
    if (attribute(&r, TCA_OPTIONS, NULL, 0) != 0 ||
        attribute(&r, TCA_BPF_FD, &fd, sizeof(fd)) != 0 ||
        attribute(&r, TCA_BPF_NAME, PROGRAM_NAME, sizeof(PROGRAM_NAME)) != 0 ||
        attribute(&r, TCA_BPF_FLAGS, &flags, sizeof(flags)) != 0) return -1;
    ((struct rtattr *)((char *)&r + start))->rta_len = (unsigned short)(r.n.nlmsg_len - start);
    return exchange(nl, &r, NULL, NULL);
}
static int detach_filter(struct netlink *nl, unsigned device) {
    struct request r; request_init(&r, RTM_DELTFILTER, NLM_F_ACK, device);
    r.t.tcm_parent = FILTER_PARENT; r.t.tcm_handle = FILTER_HANDLE;
    r.t.tcm_info = (FILTER_PRIORITY << 16) | htons(ETH_P_ALL);
    if (attribute(&r, TCA_KIND, "bpf", sizeof("bpf")) != 0) return -1;
    return exchange(nl, &r, NULL, NULL);
}
static int program_identity(const struct session *s) {
    union bpf_attr attr; memset(&attr, 0, sizeof(attr)); attr.prog_id = s->program;
    int fd = bpf_call(BPF_PROG_GET_FD_BY_ID, &attr);
    if (fd < 0) return -1;
    struct bpf_prog_info info; memset(&info, 0, sizeof(info));
    memset(&attr, 0, sizeof(attr)); attr.info.bpf_fd = (uint32_t)fd;
    attr.info.info_len = sizeof(info); attr.info.info = (uint64_t)(uintptr_t)&info;
    int result = bpf_call(BPF_OBJ_GET_INFO_BY_FD, &attr); close(fd);
    return result == 0 && info.id == s->program && info.type == BPF_PROG_TYPE_SCHED_CLS &&
        !strncmp(info.name, PROGRAM_NAME, BPF_OBJ_NAME_LEN) && !memcmp(info.tag, s->tag, BPF_TAG_SIZE) ? 0 : -1;
}
static int verify_session(struct netlink *nl, const struct session *s, const char *tun) {
    struct session current; memset(&current, 0, sizeof(current));
    unsigned mark;
    if (configured_mark(&mark) != 0 || mark != s->mark ||
        !good_name(tun) || strcmp(tun, s->tun_name) || if_nametoindex(tun) != s->tun ||
        read_boot(current.boot) != 0 || strcmp(current.boot, s->boot) ||
        list_devices(&current, tun) != 0 || current.count != s->count || program_identity(s) != 0) return -1;
    for (unsigned i = 0; i < s->count; ++i) {
        unsigned seen;
        if (current.devices[i].index != s->devices[i].index || strcmp(current.devices[i].name, s->devices[i].name) ||
            query_filter(nl, s->devices[i].index, s->program, &seen) != 0 || seen != 1) return -1;
    }
    return 0;
}
static int attach_session(struct netlink *nl, int dir, const char *tun) {
    struct session s; memset(&s, 0, sizeof(s));
    if (configured_mark(&s.mark) != 0) return FAILED;
    struct stat st;
    if (fstatat(dir, STATE_NAME, &st, AT_SYMLINK_NOFOLLOW) == 0 || errno != ENOENT) return CONFLICT;
    if (!good_name(tun) || !(s.tun = if_nametoindex(tun)) ||
        read_boot(s.boot) != 0 || list_devices(&s, tun) != 0) return UNSUPPORTED;
    memcpy(s.tun_name, tun, strlen(tun) + 1);
    struct bpf_prog_info info; int program = load_program(s.tun, s.mark, &info);
    if (program < 0) return UNSUPPORTED;
    s.program = info.id; memcpy(s.tag, info.tag, BPF_TAG_SIZE);
    int result = 0;
    /* No filter is installed until every interface has passed conflict checks. */
    for (unsigned i = 0; i < s.count; ++i) {
        unsigned seen;
        if (ensure_qdisc(nl, s.devices[i].index) != 0 ||
            query_filter(nl, s.devices[i].index, 0, &seen) != 0 || seen) { result = CONFLICT; break; }
    }
    if (!result && write_state(dir, &s) != 0) result = OWNERSHIP;
    for (unsigned i = 0; !result && i < s.count; ++i)
        if (attach_filter(nl, s.devices[i].index, program) != 0) { diagnostic("attach-filter"); result = FAILED; }
    if (!result && verify_session(nl, &s, tun) != 0) { diagnostic("verify-attached"); result = FAILED; }
    close(program);
    /* A failed partial installation deliberately retains the journal. The caller
     * holds its OUTPUT gate until detach has independently confirmed cleanup. */
    return result;
}
static int detach_session(struct netlink *nl, int dir) {
    struct session s; int loaded = read_state(dir, &s);
    if (loaded == 1) return 0;
    if (loaded != 0) return OWNERSHIP;
    char boot[37]; if (read_boot(boot) != 0) return OWNERSHIP;
    int same_boot = !strcmp(boot, s.boot), result = 0;
    for (unsigned i = 0; i < s.count; ++i) {
        unsigned device = if_nametoindex(s.devices[i].name), seen;
        if (!device) continue; /* Removing a link also removes all its TC filters. */
        if (device != s.devices[i].index) { result = OWNERSHIP; continue; }
        if (query_filter(nl, device, s.program, &seen) != 0) { result = OWNERSHIP; continue; }
        if (!seen) continue;
        if (!same_boot || program_identity(&s) != 0 || detach_filter(nl, device) != 0 ||
            query_filter(nl, device, s.program, &seen) != 0 || seen) result = OWNERSHIP;
    }
    /* Empty clsact is intentionally retained: ownership of a shared qdisc is
     * never inferred, and unrelated ingress/later egress filters are untouched. */
    if (!result && (unlinkat(dir, STATE_NAME, 0) != 0 || fsync(dir) != 0)) result = OWNERSHIP;
    return result;
}

#ifndef YUY_BPF_TEST
int main(int argc, char **argv) {
    int result = FAILED;
    if (argc == 2 && !strcmp(argv[1], "--version")) { puts("YUY-Box root-bpf 1"); return 0; }
    if (geteuid() != 0) { fputs("ROOT_BPF_PERMISSION_DENIED\n", stderr); return UNSUPPORTED; }
    if (argc == 2 && !strcmp(argv[1], "probe")) {
        unsigned mark;
        if (configured_mark(&mark) != 0) { fputs("ROOT_BPF_INVALID_MARK\n", stderr); return FAILED; }
        struct bpf_prog_info info; int fd = load_program(1, mark, &info);
        if (fd < 0) { fputs("ROOT_BPF_UNSUPPORTED\n", stderr); return UNSUPPORTED; }
        close(fd); puts("ROOT_BPF_PROBE_OK"); return 0;
    }
    int attach = argc == 4 && !strcmp(argv[1], "attach");
    int verify = argc == 4 && !strcmp(argv[1], "verify");
    int detach = argc == 3 && !strcmp(argv[1], "detach");
    if (!attach && !verify && !detach) { fputs("ROOT_BPF_INVALID_ARGUMENT\n", stderr); return FAILED; }
    int dir = open_directory(argv[detach ? 2 : 3]);
    struct netlink nl;
    if (dir < 0) { fputs("ROOT_BPF_STATE_FAILED\n", stderr); return OWNERSHIP; }
    if (nl_open(&nl) != 0) { close(dir); fputs("ROOT_BPF_UNSUPPORTED\n", stderr); return UNSUPPORTED; }
    if (attach) result = attach_session(&nl, dir, argv[2]);
    else if (detach) result = detach_session(&nl, dir);
    else {
        struct session s;
        result = read_state(dir, &s) == 0 && verify_session(&nl, &s, argv[2]) == 0 ? 0 : OWNERSHIP;
    }
    close(nl.fd); close(dir);
    if (result) { fputs("ROOT_BPF_OPERATION_FAILED\n", stderr); return result; }
    puts(attach ? "ROOT_BPF_ATTACHED" : (detach ? "ROOT_BPF_DETACHED" : "ROOT_BPF_VERIFIED"));
    return 0;
}
#endif
