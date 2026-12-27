package com.hnp.privatechatbot.util;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Checks addresses that an administrator types and the server then calls. Internal services are normal targets here,
 * so private and loopback addresses stay allowed. Addresses that no model server or webhook uses are refused, above
 * all the link-local range with the metadata service of cloud machines.
 */
public final class OutboundAddress {

    private OutboundAddress() {
    }

    /**
     * Parses an {@code http} or {@code https} address without user information.
     *
     * @param label Persian name of the setting, for the error message
     */
    public static URI parse(String raw, String label) {
        URI uri;
        try {
            uri = URI.create(raw.strip());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(label + " معتبر نیست");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (uri.getHost() == null || uri.getHost().isBlank() || !Set.of("http", "https").contains(scheme)) {
            throw new IllegalArgumentException(label + " باید با http:// یا https:// شروع شود");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(label + " نباید شامل نام کاربری یا رمز عبور باشد");
        }
        if (isReserved(uri.getHost())) {
            throw new IllegalArgumentException("میزبان مجاز نیست: " + uri.getHost());
        }
        return uri;
    }

    /** Address of a model server. A blank address means the global one. An empty list of hosts allows every host. */
    public static void requireModelServer(String raw, String allowedHosts) {
        if (raw == null || raw.isBlank()) return;
        String host = parse(raw, "آدرس سرویس مدل").getHost().toLowerCase(Locale.ROOT);
        Set<String> allowed = hosts(allowedHosts);
        if (!allowed.isEmpty() && !allowed.contains(host)) {
            throw new IllegalArgumentException("میزبان سرویس مدل در فهرست مجاز سرور (LLM_ALLOWED_HOSTS) نیست: " + host);
        }
    }

    /** True for link-local, unspecified and multicast targets, checked for every address of the host. */
    public static boolean isReserved(String host) {
        try {
            for (InetAddress address : InetAddress.getAllByName(bare(host))) {
                if (address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) return true;
            }
            return false;
        } catch (UnknownHostException ex) {
            // Nothing can be sent to a host without an address, and the name may be known only later.
            return false;
        }
    }

    public static boolean isLoopback(String host) {
        try {
            return Arrays.stream(InetAddress.getAllByName(bare(host))).anyMatch(InetAddress::isLoopbackAddress);
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    /** True when both addresses have the same scheme, host and port, so a key of one belongs to the other. */
    public static boolean sameServer(String first, String second) {
        try {
            URI a = URI.create(first.strip());
            URI b = URI.create(second.strip());
            return a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost())
                    && a.getScheme().equalsIgnoreCase(b.getScheme()) && port(a) == port(b);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Splits a list of hosts separated by commas or spaces. */
    public static Set<String> hosts(String csv) {
        return csv == null ? Set.of() : Arrays.stream(csv.split("[,\\s]+"))
                .map(value -> value.strip().toLowerCase(Locale.ROOT)).filter(value -> !value.isEmpty())
                .collect(Collectors.toSet());
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String bare(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }
}
