#include <jni.h>
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <chrono>
#include <cstring>

namespace {
void fail(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/io/IOException"), message);
}
}

extern "C" JNIEXPORT void JNICALL
Java_dev_screencopy_sender_DiscoverySocket_configureNative(JNIEnv* env, jclass, jint fd) {
    const int enabled = 1;
    if (setsockopt(fd, IPPROTO_IP, IP_PKTINFO, &enabled, sizeof(enabled)) != 0 ||
        setsockopt(fd, IPPROTO_IPV6, IPV6_RECVPKTINFO, &enabled, sizeof(enabled)) != 0) {
        fail(env, strerror(errno));
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_screencopy_sender_DiscoverySocket_receiveNative(
        JNIEnv* env, jclass, jint fd, jbyteArray output, jbyteArray address, jintArray metadata) {
    pollfd poll_fd{fd, POLLIN, 0};
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(500);
    int ready;
    do {
        const auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(
            deadline - std::chrono::steady_clock::now()).count();
        if (remaining <= 0) return -1;
        ready = poll(&poll_fd, 1, static_cast<int>(remaining));
    } while (ready < 0 && errno == EINTR);
    if (ready == 0) return -1;
    if (ready < 0) {
        fail(env, strerror(errno));
        return -1;
    }

    unsigned char data[1025];
    sockaddr_storage source{};
    iovec iov{data, sizeof(data)};
    alignas(cmsghdr) unsigned char control[CMSG_SPACE(sizeof(in_pktinfo)) +
                                            CMSG_SPACE(sizeof(in6_pktinfo))]{};
    msghdr message{};
    message.msg_name = &source;
    message.msg_namelen = sizeof(source);
    message.msg_iov = &iov;
    message.msg_iovlen = 1;
    message.msg_control = control;
    message.msg_controllen = sizeof(control);
    ssize_t length;
    do {
        length = recvmsg(fd, &message, MSG_DONTWAIT);
        if (length < 0 && errno == EINTR && std::chrono::steady_clock::now() >= deadline)
            return -1;
    } while (length < 0 && errno == EINTR);
    if (length < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) return -1;
        fail(env, strerror(errno));
        return -1;
    }
    if (message.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) {
        fail(env, "Truncated discovery packet or ingress metadata");
        return -1;
    }

    jint result[2]{};
    for (cmsghdr* item = CMSG_FIRSTHDR(&message); item; item = CMSG_NXTHDR(&message, item)) {
        if (item->cmsg_level == IPPROTO_IP && item->cmsg_type == IP_PKTINFO &&
            item->cmsg_len >= CMSG_LEN(sizeof(in_pktinfo))) {
            in_pktinfo info;
            std::memcpy(&info, CMSG_DATA(item), sizeof(info));
            if (result[0] && result[0] != info.ipi_ifindex) {
                fail(env, "Conflicting discovery ingress metadata");
                return -1;
            }
            result[0] = info.ipi_ifindex;
        } else if (item->cmsg_level == IPPROTO_IPV6 && item->cmsg_type == IPV6_PKTINFO &&
                   item->cmsg_len >= CMSG_LEN(sizeof(in6_pktinfo))) {
            in6_pktinfo info;
            std::memcpy(&info, CMSG_DATA(item), sizeof(info));
            if (result[0] && result[0] != static_cast<jint>(info.ipi6_ifindex)) {
                fail(env, "Conflicting discovery ingress metadata");
                return -1;
            }
            result[0] = static_cast<jint>(info.ipi6_ifindex);
        }
    }
    if (result[0] <= 0) {
        fail(env, "Missing discovery ingress interface");
        return -1;
    }
    const unsigned char* source_bytes;
    if (source.ss_family == AF_INET) {
        result[1] = 4;
        source_bytes = reinterpret_cast<const unsigned char*>(
            &reinterpret_cast<const sockaddr_in*>(&source)->sin_addr);
    } else if (source.ss_family == AF_INET6) {
        const auto* ipv6 = &reinterpret_cast<const sockaddr_in6*>(&source)->sin6_addr;
        if (IN6_IS_ADDR_V4MAPPED(ipv6)) {
            result[1] = 4;
            source_bytes = ipv6->s6_addr + 12;
        } else {
            result[1] = 6;
            source_bytes = ipv6->s6_addr;
        }
    } else {
        fail(env, "Unsupported discovery source family");
        return -1;
    }
    env->SetByteArrayRegion(output, 0, static_cast<jsize>(length), reinterpret_cast<jbyte*>(data));
    env->SetByteArrayRegion(address, 0, result[1] == 4 ? 4 : 16,
                            reinterpret_cast<const jbyte*>(source_bytes));
    env->SetIntArrayRegion(metadata, 0, 2, result);
    return static_cast<jint>(length);
}
