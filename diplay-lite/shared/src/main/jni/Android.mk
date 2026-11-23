LOCAL_PATH := $(call my-dir)

# Userspace lwIP TCP/IP stack for NCM Ethernet relay (no VpnService/TUN required).
# Pinned upstream source (STABLE-2_1_3_RELEASE) is restored by scripts/prepare-lwip.py.
ifeq ($(wildcard $(LOCAL_PATH)/lwip/src/include/lwip/opt.h),)
$(error lwip sources missing: run scripts/prepare-lwip.py)
endif

include $(CLEAR_VARS)
LOCAL_MODULE := lwip_ncm_relay
LOCAL_SRC_FILES := lwip_ncm_relay.c \
    lwip/src/core/init.c \
    lwip/src/core/def.c \
    lwip/src/core/inet_chksum.c \
    lwip/src/core/ip.c \
    lwip/src/core/mem.c \
    lwip/src/core/memp.c \
    lwip/src/core/netif.c \
    lwip/src/core/pbuf.c \
    lwip/src/core/raw.c \
    lwip/src/core/sys.c \
    lwip/src/core/tcp.c \
    lwip/src/core/tcp_in.c \
    lwip/src/core/tcp_out.c \
    lwip/src/core/timeouts.c \
    lwip/src/core/udp.c \
    lwip/src/core/ipv4/etharp.c \
    lwip/src/core/ipv4/icmp.c \
    lwip/src/core/ipv4/ip4.c \
    lwip/src/core/ipv4/ip4_addr.c \
    lwip/src/core/ipv4/ip4_frag.c \
    lwip/src/core/ipv6/ethip6.c \
    lwip/src/core/ipv6/icmp6.c \
    lwip/src/core/ipv6/inet6.c \
    lwip/src/core/ipv6/ip6.c \
    lwip/src/core/ipv6/ip6_addr.c \
    lwip/src/core/ipv6/mld6.c \
    lwip/src/core/ipv6/nd6.c \
    lwip/src/netif/ethernet.c

LOCAL_C_INCLUDES := $(LOCAL_PATH)/lwip_port \
    $(LOCAL_PATH)/lwip/src/include

LOCAL_CFLAGS := -O2 -Wno-unused-parameter -Wno-sign-compare
LOCAL_LDLIBS := -llog
include $(BUILD_SHARED_LIBRARY)
