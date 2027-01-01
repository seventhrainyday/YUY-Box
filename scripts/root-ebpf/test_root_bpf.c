/* SPDX-License-Identifier: Apache-2.0 */
#define YUY_BPF_TEST
#include "root_bpf.c"
#include <assert.h>

/* Run the actual emitted instructions with the packet fields the classifier
 * may inspect. This test never loads a BPF program or changes a network link.
 */
static int run_program_mark(unsigned mark, unsigned protocol, unsigned target, unsigned capture, unsigned *result_mark) {
    struct bpf_insn code[32];
    size_t count = redirect_program(code, target, capture);
    struct __sk_buff packet; memset(&packet, 0, sizeof(packet));
    packet.mark = mark; packet.protocol = protocol;
    uint64_t reg[11] = {0}; reg[1] = (uint64_t)(uintptr_t)&packet;
    for (size_t pc = 0, steps = 0; pc < count && steps++ < 128; ++pc) {
        const struct bpf_insn i = code[pc];
        switch (i.code) {
            case BPF_ALU64 | BPF_MOV | BPF_X: reg[i.dst_reg] = reg[i.src_reg]; break;
            case BPF_ALU64 | BPF_MOV | BPF_K: reg[i.dst_reg] = (uint64_t)(int64_t)i.imm; break;
            case BPF_ALU | BPF_AND | BPF_K: reg[i.dst_reg] = (uint32_t)reg[i.dst_reg] & (uint32_t)i.imm; break;
            case BPF_LDX | BPF_W | BPF_MEM:
                assert(reg[i.src_reg] == (uint64_t)(uintptr_t)&packet);
                assert(i.off >= 0 && (size_t)i.off + sizeof(uint32_t) <= sizeof(packet));
                reg[i.dst_reg] = *(uint32_t *)((char *)&packet + i.off); break;
            case BPF_STX | BPF_W | BPF_MEM:
                assert(reg[i.dst_reg] == (uint64_t)(uintptr_t)&packet);
                assert(i.off == offsetof(struct __sk_buff, mark));
                packet.mark = (uint32_t)reg[i.src_reg]; break;
            case BPF_JMP | BPF_JEQ | BPF_K:
                if (reg[i.dst_reg] == (uint64_t)(int64_t)i.imm) pc += i.off;
                break;
            case BPF_JMP | BPF_JNE | BPF_K:
                if (reg[i.dst_reg] != (uint64_t)(int64_t)i.imm) pc += i.off;
                break;
            case BPF_JMP | BPF_CALL:
                assert(i.imm == BPF_FUNC_redirect && reg[1] == target && reg[2] == 0);
                reg[0] = TC_ACT_REDIRECT; break;
            case BPF_JMP | BPF_EXIT:
                *result_mark = packet.mark; return (int)reg[0];
            default: assert(!"unexpected BPF instruction");
        }
    }
    assert(!"unterminated BPF program"); return -999;
}
static int run_program(unsigned mark, unsigned protocol, unsigned target, unsigned *result_mark) {
    return run_program_mark(mark, protocol, target, CAPTURE_MARK, result_mark);
}
static void test_program(void) {
    unsigned result;
    assert(run_program(0, htons(ETH_P_IP), 9, &result) == TC_ACT_UNSPEC && result == 0);
    assert(run_program(0x55, htons(ETH_P_IPV6), 9, &result) == TC_ACT_UNSPEC && result == 0x55);
    assert(run_program(CAPTURE_MARK, htons(ETH_P_IP), 9, &result) == TC_ACT_REDIRECT && result == 0);
    assert(run_program(CAPTURE_MARK | 0x55, htons(ETH_P_IP), 127, &result) == TC_ACT_REDIRECT && result == 0x55);
    assert(run_program(CAPTURE_MARK, htons(ETH_P_IPV6), 9, &result) == TC_ACT_SHOT && result == CAPTURE_MARK);
    assert(run_program(CAPTURE_MARK, htons(ETH_P_ARP), 9, &result) == TC_ACT_SHOT);
    for (unsigned bit = 0; bit < 32; ++bit) {
        unsigned capture = 1U << bit, foreign = (bit == 31 ? 1U : 0x80000000U);
        assert(run_program_mark(capture | foreign, htons(ETH_P_IP), 9, capture, &result) == TC_ACT_REDIRECT);
        assert(result == foreign);
        assert(run_program_mark(foreign, htons(ETH_P_IP), 9, capture, &result) == TC_ACT_UNSPEC);
        assert(result == foreign);
        assert(run_program_mark(capture, htons(ETH_P_IPV6), 9, capture, &result) == TC_ACT_SHOT);
    }
}
static void test_configured_mark(void) {
    unsigned mark;
    unsetenv("YUY_ROOT_CAPTURE_MARK");
    assert(configured_mark(&mark) == 0 && mark == CAPTURE_MARK);
    const char *invalid[] = {"", "-1", "+1", "0", "3", "0x1000000", "4294967296", " 2", "2\n", "2;true"};
    for (unsigned i = 0; i < sizeof(invalid) / sizeof(invalid[0]); ++i) {
        assert(setenv("YUY_ROOT_CAPTURE_MARK", invalid[i], 1) == 0);
        assert(configured_mark(&mark) != 0);
    }
    assert(setenv("YUY_ROOT_CAPTURE_MARK", "33554432", 1) == 0);
    assert(configured_mark(&mark) == 0 && mark == 0x02000000U);
    assert(setenv("YUY_ROOT_CAPTURE_MARK", "2147483648", 1) == 0);
    assert(configured_mark(&mark) == 0 && mark == 0x80000000U);
    unsetenv("YUY_ROOT_CAPTURE_MARK");
}
static void make_filter(struct request *r, unsigned device, unsigned id, unsigned flags) {
    request_init(r, RTM_NEWTFILTER, 0, device);
    r->t.tcm_parent = FILTER_PARENT; r->t.tcm_handle = FILTER_HANDLE;
    r->t.tcm_info = (FILTER_PRIORITY << 16) | htons(ETH_P_ALL);
    assert(attribute(r, TCA_KIND, "bpf", sizeof("bpf")) == 0);
    size_t start = NLMSG_ALIGN(r->n.nlmsg_len);
    assert(attribute(r, TCA_OPTIONS, NULL, 0) == 0);
    assert(attribute(r, TCA_BPF_ID, &id, sizeof(id)) == 0);
    assert(attribute(r, TCA_BPF_FLAGS, &flags, sizeof(flags)) == 0);
    ((struct rtattr *)((char *)r + start))->rta_len = (unsigned short)(r->n.nlmsg_len - start);
}
static void test_filter_ownership(void) {
    struct request r; struct filter_query q;
    request_init(&r, RTM_NEWTFILTER, 0, 1);
    r.t.tcm_parent = FILTER_PARENT; r.t.tcm_info = (FILTER_PRIORITY << 16) | htons(ETH_P_ALL);
    assert(attribute(&r, TCA_KIND, "bpf", sizeof("bpf")) == 0);
    q = (struct filter_query){1, 77, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && !q.seen && !q.conflict);
    r.t.tcm_handle = FILTER_HANDLE;
    assert(filter_message(&r.n, &q) == 0 && q.conflict); // An object without identity is never accepted.
    make_filter(&r, 1, 77, TCA_BPF_FLAG_ACT_DIRECT);
    q = (struct filter_query){1, 77, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && q.seen == 1 && !q.conflict);
    q = (struct filter_query){1, 78, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && q.conflict);
    q = (struct filter_query){1, 0, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && q.conflict);
    make_filter(&r, 1, 77, 0); q = (struct filter_query){1, 77, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && q.conflict);
    make_filter(&r, 1, 77, TCA_BPF_FLAG_ACT_DIRECT); r.t.tcm_handle++;
    q = (struct filter_query){1, 77, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && !q.seen && q.conflict);
    r.t.tcm_info = (2U << 16) | htons(ETH_P_ALL); q = (struct filter_query){1, 77, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && !q.seen && !q.conflict);
    make_filter(&r, 2, 77, TCA_BPF_FLAG_ACT_DIRECT); q = (struct filter_query){1, 77, 0, 0};
    assert(filter_message(&r.n, &q) == 0 && !q.seen && !q.conflict);
    make_filter(&r, 1, 77, TCA_BPF_FLAG_ACT_DIRECT); r.n.nlmsg_len--;
    q = (struct filter_query){1, 77, 0, 0}; assert(filter_message(&r.n, &q) != 0);
}
static int parse(const char *value, struct session *s) {
    FILE *f = fmemopen((void *)value, strlen(value), "r"); assert(f);
    int result = parse_state(f, s); fclose(f); return result;
}
static void test_state(void) {
    struct session s;
    const char *valid = "YUYBPF1 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef\n1 lo\n";
    assert(parse(valid, &s) == 0 && s.program == 77 && s.tun == 9 && s.count == 1);
    assert(s.mark == CAPTURE_MARK);
    assert(!strcmp(s.devices[0].name, "lo") && s.tag[0] == 1 && s.tag[7] == 0xef);
    const char *dynamic = "YUYBPF2 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef 33554432\n1 lo\n";
    assert(parse(dynamic, &s) == 0 && s.mark == 0x02000000U);
    assert(parse("YUYBPF2 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef 3\n1 lo\n", &s) != 0);
    assert(parse("YUYBPF2 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef 4294967296\n1 lo\n", &s) != 0);
    assert(parse("YUYBPF2 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef -2147483648\n1 lo\n", &s) != 0);
    assert(parse("YUYBPF2 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef\n1 lo\n", &s) != 0);
    assert(parse("YUYBPF1 00000000-0000-0000-0000-000000000000 0 9 yuyrtun 1 0123456789abcdef\n1 lo\n", &s) != 0);
    assert(parse("YUYBPF1 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 0 0123456789abcdef\n", &s) != 0);
    assert(parse("YUYBPF1 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 129 0123456789abcdef\n", &s) != 0);
    assert(parse("YUYBPF1 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdeg\n1 lo\n", &s) != 0);
    assert(parse("YUYBPF1 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 2 0123456789abcdef\n1 lo\n1 wlan0\n", &s) != 0);
    assert(parse("YUYBPF1 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef\n1 ../x\n", &s) != 0);
    assert(parse("YUYBPF1 00000000-0000-0000-0000-000000000000 77 9 yuyrtun 1 0123456789abcdef\n1 lo\nextra\n", &s) != 0);
}
static void test_local_capture(void) {
    struct session s; memset(&s, 0, sizeof(s));
    assert(list_devices(&s, "lo") != 0);
    assert(list_devices(&s, "yuyrtun") == 0);
    assert(s.count == 1 && s.devices[0].index == if_nametoindex("lo") && !strcmp(s.devices[0].name, "lo"));
    struct request r; memset(&r, 0, sizeof(r)); r.n.nlmsg_len = sizeof(r) - 2;
    assert(attribute(&r, TCA_KIND, "bpf", 4) != 0);
}
int main(void) {
    test_program(); test_configured_mark(); test_filter_ownership(); test_state(); test_local_capture();
    puts("root-bpf instruction, ownership, state, local-capture: PASS"); return 0;
}
