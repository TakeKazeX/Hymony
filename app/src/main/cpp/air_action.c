/*
 * Minimal nl80211 Public Action Frame transmitter for Hymony air-receive.
 * Sends a caller-supplied 802.11 Public Action body on a Wi-Fi interface at a
 * specified channel frequency, filling the local interface MAC into the 802.11
 * SA header and optionally at a caller-specified offset inside the body.
 */
#include <errno.h>
#include <linux/genetlink.h>
#include <linux/netlink.h>
#include <linux/nl80211.h>
#include <net/if.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define MAX_BODY_LEN 1024
#define MAX_FRAME_LEN (24 + MAX_BODY_LEN)

static int nl_seq = 1;

static int parse_mac(const char *s, uint8_t out[6]) {
    unsigned int b[6];
    char extra = 0;
    if (sscanf(s, "%02x:%02x:%02x:%02x:%02x:%02x%c",
               &b[0], &b[1], &b[2], &b[3], &b[4], &b[5], &extra) != 6) {
        return -1;
    }
    for (int i = 0; i < 6; i++) {
        if (b[i] > 0xff) return -1;
        out[i] = (uint8_t)b[i];
    }
    return 0;
}

static int parse_hex(const char *s, uint8_t *out, size_t max_len) {
    size_t len = strlen(s);
    if (len == 0 || (len % 2) != 0 || (len / 2) > max_len) return -1;
    for (size_t i = 0; i < len / 2; i++) {
        unsigned int v = 0;
        char pair[3] = { s[i * 2], s[i * 2 + 1], '\0' };
        char *end = NULL;
        v = (unsigned int)strtoul(pair, &end, 16);
        if (!end || *end != '\0' || v > 0xff) return -1;
        out[i] = (uint8_t)v;
    }
    return (int)(len / 2);
}

static int get_iface_mac(const char *ifname, uint8_t out[6]) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return -1;
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, ifname, IFNAMSIZ - 1);
    int rc = ioctl(fd, SIOCGIFHWADDR, &ifr);
    close(fd);
    if (rc < 0) return -1;
    memcpy(out, ifr.ifr_hwaddr.sa_data, 6);
    return 0;
}

static uint8_t *put_nlattr(uint8_t *p, uint16_t type, const void *data, uint16_t len) {
    struct nlattr *na = (struct nlattr *)p;
    na->nla_type = type;
    na->nla_len = (uint16_t)(NLA_HDRLEN + len);
    if (len > 0 && data) memcpy(p + NLA_HDRLEN, data, len);
    size_t aligned = NLA_ALIGN(na->nla_len);
    if (aligned > na->nla_len) memset(p + na->nla_len, 0, aligned - na->nla_len);
    return p + aligned;
}

static uint8_t *put_u32(uint8_t *p, uint16_t type, uint32_t v) {
    return put_nlattr(p, type, &v, sizeof(v));
}

static uint8_t *put_flag(uint8_t *p, uint16_t type) {
    return put_nlattr(p, type, NULL, 0);
}

static int open_genl(void) {
    int fd = socket(AF_NETLINK, SOCK_RAW, NETLINK_GENERIC);
    if (fd < 0) return -1;
    struct sockaddr_nl sa;
    memset(&sa, 0, sizeof(sa));
    sa.nl_family = AF_NETLINK;
    if (bind(fd, (struct sockaddr *)&sa, sizeof(sa)) < 0) {
        close(fd);
        return -1;
    }
    struct timeval tv = { .tv_sec = 2, .tv_usec = 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    return fd;
}

static int resolve_nl80211_family(int fd) {
    uint8_t buf[256];
    memset(buf, 0, sizeof(buf));
    struct nlmsghdr *nlh = (struct nlmsghdr *)buf;
    struct genlmsghdr *gh = (struct genlmsghdr *)(buf + NLMSG_HDRLEN);
    uint8_t *p = buf + NLMSG_HDRLEN + GENL_HDRLEN;

    nlh->nlmsg_type = GENL_ID_CTRL;
    nlh->nlmsg_flags = NLM_F_REQUEST;
    nlh->nlmsg_seq = (uint32_t)(nl_seq++);
    gh->cmd = CTRL_CMD_GETFAMILY;
    gh->version = 1;

    p = put_nlattr(p, CTRL_ATTR_FAMILY_NAME, "nl80211", 8);
    nlh->nlmsg_len = (uint32_t)(p - buf);

    if (send(fd, buf, nlh->nlmsg_len, 0) < 0) return -1;

    uint8_t rbuf[4096];
    ssize_t n = recv(fd, rbuf, sizeof(rbuf), 0);
    if (n < (ssize_t)(NLMSG_HDRLEN + GENL_HDRLEN)) return -1;

    struct nlmsghdr *rnlh = (struct nlmsghdr *)rbuf;
    if (rnlh->nlmsg_type == NLMSG_ERROR) return -1;

    uint8_t *attr = rbuf + NLMSG_HDRLEN + GENL_HDRLEN;
    size_t rem = (size_t)n - (NLMSG_HDRLEN + GENL_HDRLEN);
    while (rem >= NLA_HDRLEN) {
        struct nlattr *na = (struct nlattr *)attr;
        if (na->nla_len < NLA_HDRLEN || na->nla_len > rem) break;
        if ((na->nla_type & NLA_TYPE_MASK) == CTRL_ATTR_FAMILY_ID && na->nla_len >= NLA_HDRLEN + 2) {
            uint16_t fid = 0;
            memcpy(&fid, attr + NLA_HDRLEN, 2);
            return (int)fid;
        }
        size_t step = NLA_ALIGN(na->nla_len);
        if (step > rem) break;
        attr += step;
        rem -= step;
    }
    return -1;
}

static int send_action_frame(int fd, int family, uint32_t ifindex, uint32_t freq,
                             const uint8_t *frame, size_t frame_len) {
    uint8_t buf[2048];
    memset(buf, 0, sizeof(buf));
    struct nlmsghdr *nlh = (struct nlmsghdr *)buf;
    struct genlmsghdr *gh = (struct genlmsghdr *)(buf + NLMSG_HDRLEN);
    uint8_t *p = buf + NLMSG_HDRLEN + GENL_HDRLEN;

    nlh->nlmsg_type = (uint16_t)family;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    nlh->nlmsg_seq = (uint32_t)(nl_seq++);
    gh->cmd = NL80211_CMD_FRAME;
    gh->version = 0;

    p = put_u32(p, NL80211_ATTR_IFINDEX, ifindex);
    p = put_u32(p, NL80211_ATTR_WIPHY_FREQ, freq);
    p = put_u32(p, NL80211_ATTR_DURATION, 200);
    p = put_flag(p, NL80211_ATTR_OFFCHANNEL_TX_OK);
    p = put_nlattr(p, NL80211_ATTR_FRAME, frame, (uint16_t)frame_len);
    nlh->nlmsg_len = (uint32_t)(p - buf);

    if (send(fd, buf, nlh->nlmsg_len, 0) < 0) return -errno;

    uint8_t rbuf[2048];
    for (int tries = 0; tries < 8; tries++) {
        ssize_t n = recv(fd, rbuf, sizeof(rbuf), 0);
        if (n < (ssize_t)NLMSG_HDRLEN) return -EIO;
        for (struct nlmsghdr *h = (struct nlmsghdr *)rbuf;
             NLMSG_OK(h, (size_t)n);
             h = NLMSG_NEXT(h, n)) {
            if (h->nlmsg_seq != nlh->nlmsg_seq) continue;
            if (h->nlmsg_type == NLMSG_ERROR &&
                h->nlmsg_len >= NLMSG_HDRLEN + sizeof(struct nlmsgerr)) {
                struct nlmsgerr *err = (struct nlmsgerr *)NLMSG_DATA(h);
                return err->error;
            }
        }
    }
    return -ETIMEDOUT;
}

int main(int argc, char **argv) {
    /*
     * Usage: libhymony_action.so <ifname> <freq_mhz> <dst_mac> <body_hex>
     *                            <mac_offset> <seq_offset> <count> <interval_ms>
     */
    if (argc != 9) {
        fprintf(stderr, "invalid arguments\n");
        return 2;
    }

    const char *ifname = argv[1];
    size_t iflen = strlen(ifname);
    if (iflen == 0 || iflen >= IFNAMSIZ) {
        fprintf(stderr, "invalid interface\n");
        return 2;
    }

    long freq = strtol(argv[2], NULL, 10);
    if (freq < 2412 || freq > 5885) {
        fprintf(stderr, "invalid frequency\n");
        return 2;
    }

    uint8_t dst_mac[6];
    if (parse_mac(argv[3], dst_mac) != 0) {
        fprintf(stderr, "invalid dst mac\n");
        return 2;
    }

    uint8_t body[MAX_BODY_LEN];
    int body_len = parse_hex(argv[4], body, MAX_BODY_LEN);
    if (body_len <= 0) {
        fprintf(stderr, "invalid body\n");
        return 2;
    }

    long mac_offset = strtol(argv[5], NULL, 10);
    long seq_offset = strtol(argv[6], NULL, 10);
    long count = strtol(argv[7], NULL, 10);
    long interval_ms = strtol(argv[8], NULL, 10);

    if (mac_offset >= 0 && (mac_offset + 6) > body_len) {
        fprintf(stderr, "invalid mac offset\n");
        return 2;
    }
    if (seq_offset >= 0 && (seq_offset + 2) > body_len) {
        fprintf(stderr, "invalid seq offset\n");
        return 2;
    }
    if (count < 1 || count > 20 || interval_ms < 50 || interval_ms > 1000) {
        fprintf(stderr, "invalid burst parameters\n");
        return 2;
    }

    uint32_t ifindex = if_nametoindex(ifname);
    if (ifindex == 0 && strcmp(ifname, "p2p0") == 0) {
        ifname = "wlan0";
        ifindex = if_nametoindex(ifname);
    }
    if (ifindex == 0) {
        fprintf(stderr, "interface not found: %s\n", ifname);
        return 1;
    }

    uint8_t src_mac[6];
    if (get_iface_mac(ifname, src_mac) != 0) {
        fprintf(stderr, "failed to read mac: %s\n", strerror(errno));
        return 1;
    }

    if (mac_offset >= 0) {
        memcpy(body + mac_offset, src_mac, 6);
    }

    int fd = open_genl();
    if (fd < 0) {
        fprintf(stderr, "netlink open failed: %s\n", strerror(errno));
        return 1;
    }

    int family = resolve_nl80211_family(fd);
    if (family < 0) {
        fprintf(stderr, "nl80211 family not found\n");
        close(fd);
        return 1;
    }

    uint8_t frame[MAX_FRAME_LEN];
    memset(frame, 0, 24);
    frame[0] = 0xd0; /* 802.11 Action management frame */
    frame[1] = 0x00;
    memcpy(frame + 4, dst_mac, 6);  /* DA */
    memcpy(frame + 10, src_mac, 6); /* SA */
    memcpy(frame + 16, dst_mac, 6); /* BSSID */

    int sent = 0;
    int last_rc = 0;
    uint16_t seq_base = (uint16_t)(((time(NULL) & 0x0fff) << 4) + 1);
    for (long i = 0; i < count; i++) {
        if (seq_offset >= 0) {
            uint16_t seq = (uint16_t)(seq_base + i);
            body[seq_offset] = (uint8_t)(seq & 0xff);
            body[seq_offset + 1] = (uint8_t)((seq >> 8) & 0xff);
        }
        memcpy(frame + 24, body, (size_t)body_len);
        int rc = send_action_frame(fd, family, ifindex, (uint32_t)freq, frame, (size_t)(24 + body_len));
        if (rc == 0) {
            sent++;
        } else {
            last_rc = rc;
        }
        if (i + 1 < count) {
            usleep((useconds_t)(interval_ms * 1000));
        }
    }

    close(fd);
    if (sent == 0) {
        fprintf(stderr, "tx failed: %d\n", last_rc);
        return 1;
    }
    printf("sent=%d/%ld if=%s freq=%ld\n", sent, count, ifname, freq);
    return 0;
}
