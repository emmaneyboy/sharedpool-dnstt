/*
 * badvpn udpgw wire-format codec for Android diagnostics.
 *
 * This is an independent implementation of the badvpn-udpgw framing used by
 * badvpn's udpgw.c / protocol/packetproto.c (BSD-3-Clause, Ambroz Bizjak):
 *
 *   [uint16 LE body length][flags u8][conid uint16 LE]
 *   [addr 4 or 16 bytes][port uint16 BE][payload]
 *
 * A keepalive frame is exactly: length=3, flags=1 (KEEPALIVE), conid=0x0000,
 * with no address, port or payload. The production data plane is implemented
 * in Go (go-core/udpgw); this library exists so the Android Settings screen can
 * run an on-device codec self-test and so the framing cannot silently drift
 * from the reference semantics.
 */
#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define UDPGW_FLAG_KEEPALIVE 0x01u
#define UDPGW_FLAG_REBIND 0x02u
#define UDPGW_FLAG_DNS 0x04u
#define UDPGW_FLAG_IPV6 0x08u

#define UDPGW_HEADER_MIN 5u /* flags + conid */
#define UDPGW_MAX_FRAME (2u + 0xFFFFu)

typedef struct {
    uint8_t flags;
    uint16_t conid;
    uint8_t addr[16];
    size_t addrlen;
    uint16_t port;
    const uint8_t *payload;
    size_t payload_len;
} udpgw_frame;

static int encode_frame(uint8_t flags, uint16_t conid,
                        const uint8_t *addr, size_t addrlen, uint16_t port,
                        const uint8_t *payload, size_t payload_len,
                        uint8_t *out, size_t out_cap, size_t *out_len)
{
    size_t body_len;
    size_t total;
    size_t pos = 0;

    if (!out || !out_len)
        return -1;

    if (flags & UDPGW_FLAG_KEEPALIVE) {
        /* Keepalives never carry an endpoint or payload. */
        if (addrlen != 0 || payload_len != 0 || port != 0)
            return -1;
        body_len = 3;
    } else {
        if (addrlen == 4) {
            flags &= (uint8_t)~UDPGW_FLAG_IPV6;
        } else if (addrlen == 16) {
            flags |= UDPGW_FLAG_IPV6;
        } else {
            return -1;
        }
        if (!addr)
            return -1;
        if (payload_len > 0 && !payload)
            return -1;
        body_len = 1u + 2u + addrlen + 2u + payload_len;
        if (body_len > 0xFFFFu)
            return -1;
    }

    total = 2u + body_len;
    if (out_cap < total)
        return -1;

    /* PacketProto length prefix: little-endian, body only. */
    out[pos++] = (uint8_t)(body_len & 0xFFu);
    out[pos++] = (uint8_t)((body_len >> 8) & 0xFFu);
    out[pos++] = flags;
    /* conid is little-endian in badvpn's packetproto. */
    out[pos++] = (uint8_t)(conid & 0xFFu);
    out[pos++] = (uint8_t)((conid >> 8) & 0xFFu);

    if (!(flags & UDPGW_FLAG_KEEPALIVE)) {
        memcpy(out + pos, addr, addrlen);
        pos += addrlen;
        /* UDP port follows network byte order (big-endian). */
        out[pos++] = (uint8_t)((port >> 8) & 0xFFu);
        out[pos++] = (uint8_t)(port & 0xFFu);
        if (payload_len > 0) {
            memcpy(out + pos, payload, payload_len);
            pos += payload_len;
        }
    }

    *out_len = pos;
    return 0;
}

static int decode_frame(const uint8_t *buf, size_t len, udpgw_frame *f)
{
    size_t body_len;
    size_t addrlen;
    size_t need;
    size_t pos;

    if (!buf || !f || len < 5)
        return -1;
    body_len = (size_t)buf[0] | ((size_t)buf[1] << 8);
    if (body_len + 2u != len)
        return -1;

    memset(f, 0, sizeof(*f));
    f->flags = buf[2];
    f->conid = (uint16_t)((uint16_t)buf[3] | ((uint16_t)buf[4] << 8));

    if (f->flags & UDPGW_FLAG_KEEPALIVE) {
        if (body_len != 3)
            return -1;
        f->addrlen = 0;
        f->port = 0;
        f->payload = NULL;
        f->payload_len = 0;
        return 0;
    }

    addrlen = (f->flags & UDPGW_FLAG_IPV6) ? 16u : 4u;
    need = 1u + 2u + addrlen + 2u;
    if (body_len < need)
        return -1;

    pos = 5;
    memcpy(f->addr, buf + pos, addrlen);
    pos += addrlen;
    f->addrlen = addrlen;
    /* UDP port is big-endian. */
    f->port = (uint16_t)(((uint16_t)buf[pos] << 8) | (uint16_t)buf[pos + 1]);
    pos += 2;
    f->payload = buf + pos;
    f->payload_len = len - pos;
    return 0;
}

static int bytes_equal(const uint8_t *a, const uint8_t *b, size_t n)
{
    return memcmp(a, b, n) == 0;
}

/* Runs deterministic encoder/decoder vectors and returns "ok: ..." or an error
 * string. Called from UdpgwNative.selfTest(). */
static int run_self_test(char *msg, size_t msg_cap)
{
    /* Vector 1: badvpn-style IPv4 datagram to 1.2.3.4:443 with payload "abc". */
    static const uint8_t vec_ipv4[] = {
        0x0c, 0x00,             /* body length = 12 (LE) */
        0x00,                   /* flags */
        0x34, 0x12,             /* conid = 0x1234 (LE) */
        0x01, 0x02, 0x03, 0x04, /* IPv4 1.2.3.4 */
        0x01, 0xbb,             /* port 443 (BE) */
        'a', 'b', 'c'
    };
    static const uint8_t addr4[] = {1, 2, 3, 4};
    static const uint8_t payload_abc[] = {'a', 'b', 'c'};
    static const uint8_t vec_keepalive[] = {0x03, 0x00, 0x01, 0x00, 0x00};
    static const uint8_t addr6[] = {
        0x20, 0x01, 0x0d, 0xb8, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01
    };
    static const uint8_t payload_hi[] = {'h', 'i'};
    uint8_t buf[64];
    uint8_t buf6[64];
    size_t n = 0;
    size_t n6 = 0;
    udpgw_frame f;

    if (encode_frame(0, 0x1234, addr4, 4, 443, payload_abc, 3, buf, sizeof(buf), &n) != 0 || n != sizeof(vec_ipv4)) {
        snprintf(msg, msg_cap, "error: IPv4 encode length mismatch");
        return -1;
    }
    if (!bytes_equal(buf, vec_ipv4, sizeof(vec_ipv4))) {
        snprintf(msg, msg_cap, "error: IPv4 wire vector mismatch");
        return -1;
    }
    if (decode_frame(buf, n, &f) != 0 || f.flags != 0 || f.conid != 0x1234 ||
        f.addrlen != 4 || !bytes_equal(f.addr, addr4, 4) || f.port != 443 ||
        f.payload_len != 3 || !bytes_equal(f.payload, payload_abc, 3)) {
        snprintf(msg, msg_cap, "error: IPv4 decode mismatch");
        return -1;
    }

    if (encode_frame(UDPGW_FLAG_KEEPALIVE, 0, NULL, 0, 0, NULL, 0, buf, sizeof(buf), &n) != 0 ||
        n != sizeof(vec_keepalive) || !bytes_equal(buf, vec_keepalive, sizeof(vec_keepalive))) {
        snprintf(msg, msg_cap, "error: keepalive wire vector mismatch");
        return -1;
    }
    if (decode_frame(buf, n, &f) != 0 || f.flags != 1 || f.conid != 0 || f.addrlen != 0 || f.payload_len != 0) {
        snprintf(msg, msg_cap, "error: keepalive decode mismatch");
        return -1;
    }

    /* IPv6 + REBIND + DNS flags, conid 0xabcd, [2001:db8::1]:5353, "hi". */
    if (encode_frame((uint8_t)(UDPGW_FLAG_REBIND | UDPGW_FLAG_DNS | UDPGW_FLAG_IPV6), 0xabcd,
                     addr6, 16, 5353, payload_hi, 2, buf6, sizeof(buf6), &n6) != 0) {
        snprintf(msg, msg_cap, "error: IPv6 encode failed");
        return -1;
    }
    if (n6 != 2u + 1u + 2u + 16u + 2u + 2u) {
        snprintf(msg, msg_cap, "error: IPv6 length mismatch");
        return -1;
    }
    if (decode_frame(buf6, n6, &f) != 0 ||
        f.flags != (UDPGW_FLAG_REBIND | UDPGW_FLAG_DNS | UDPGW_FLAG_IPV6) ||
        f.conid != 0xabcd || f.addrlen != 16 || !bytes_equal(f.addr, addr6, 16) ||
        f.port != 5353 || f.payload_len != 2 || !bytes_equal(f.payload, payload_hi, 2)) {
        snprintf(msg, msg_cap, "error: IPv6 decode mismatch");
        return -1;
    }

    /* Bounds and malformed frames must be rejected, never read out of bounds. */
    if (decode_frame(buf6, n6 - 1, &f) == 0) {
        snprintf(msg, msg_cap, "error: truncated frame accepted");
        return -1;
    }
    if (decode_frame(vec_keepalive, 4, &f) == 0) {
        snprintf(msg, msg_cap, "error: short keepalive accepted");
        return -1;
    }
    if (encode_frame(0, 1, addr4, 5, 53, NULL, 0, buf, sizeof(buf), &n) == 0) {
        snprintf(msg, msg_cap, "error: invalid address length accepted");
        return -1;
    }

    snprintf(msg, msg_cap, "ok: badvpn udpgw IPv4, keepalive, IPv6 and bounds vectors match");
    return 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_sharedpool_dnstt_core_UdpgwNative_nativeEncode(JNIEnv *env, jclass clazz,
                                                        jint flags, jint conid,
                                                        jbyteArray addr, jint port,
                                                        jbyteArray payload)
{
    uint8_t addr_buf[16];
    uint8_t *payload_buf = NULL;
    uint8_t *out;
    size_t addrlen;
    size_t payload_len = 0;
    size_t out_len = 0;
    jbyteArray result;

    (void)clazz;
    if (!addr)
        return NULL;
    addrlen = (size_t)(*env)->GetArrayLength(env, addr);
    if (addrlen != 4 && addrlen != 16)
        return NULL;
    (*env)->GetByteArrayRegion(env, addr, 0, (jsize)addrlen, (jbyte *)addr_buf);

    if (payload) {
        payload_len = (size_t)(*env)->GetArrayLength(env, payload);
        if (payload_len > 65000u)
            return NULL;
        payload_buf = (uint8_t *)malloc(payload_len ? payload_len : 1u);
        if (!payload_buf)
            return NULL;
        if (payload_len)
            (*env)->GetByteArrayRegion(env, payload, 0, (jsize)payload_len, (jbyte *)payload_buf);
    }

    /* Heap-allocate: a maximal frame is ~64 KiB, which is unkind to small
     * worker thread stacks. */
    out = (uint8_t *)malloc(UDPGW_MAX_FRAME);
    if (!out) {
        free(payload_buf);
        return NULL;
    }
    if (encode_frame((uint8_t)flags, (uint16_t)conid, addr_buf, addrlen,
                     (uint16_t)port, payload_buf, payload_len,
                     out, UDPGW_MAX_FRAME, &out_len) != 0) {
        free(payload_buf);
        free(out);
        return NULL;
    }
    free(payload_buf);

    result = (*env)->NewByteArray(env, (jsize)out_len);
    if (!result) {
        free(out);
        return NULL;
    }
    (*env)->SetByteArrayRegion(env, result, 0, (jsize)out_len, (const jbyte *)out);
    free(out);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_sharedpool_dnstt_core_UdpgwNative_nativeSelfTest(JNIEnv *env, jclass clazz)
{
    char msg[160];
    (void)clazz;
    (void)run_self_test(msg, sizeof(msg));
    return (*env)->NewStringUTF(env, msg);
}
