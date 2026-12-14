package com.llf.ai.types.security;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Arrays;

/**
 * Shared RFC 6890 / SSRF IP classification utility for outbound policies
 * (SSH, DB, and runtime AI model providers).
 */
public final class OutboundIpPolicy {

    private OutboundIpPolicy() {
    }

    public static boolean isRestricted(InetAddress address) {
        if (address == null) {
            return true;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        if (address instanceof Inet4Address) {
            return isRestrictedIpv4(address.getAddress());
        }
        if (address instanceof Inet6Address) {
            return isRestrictedIpv6(address.getAddress());
        }
        return true;
    }

    private static boolean isRestrictedIpv4(byte[] bytes) {
        if (bytes == null || bytes.length != 4) {
            return true;
        }
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        int third = bytes[2] & 0xff;
        return first == 0
                || first == 10
                || (first == 100 && second >= 64 && second <= 127)
                || first == 127
                || (first == 169 && second == 254)
                || (first == 172 && second >= 16 && second <= 31)
                || (first == 192 && second == 0 && (third == 0 || third == 2))
                || (first == 192 && second == 88 && third == 99)
                || (first == 192 && second == 168)
                || (first == 198 && (second == 18 || second == 19))
                || (first == 198 && second == 51 && third == 100)
                || (first == 203 && second == 0 && third == 113)
                || first >= 224;
    }

    private static boolean isRestrictedIpv6(byte[] bytes) {
        if (bytes == null || bytes.length != 16) {
            return true;
        }
        if (isIpv4Mapped(bytes) || isIpv4Compatible(bytes) || isNat64WellKnown(bytes)) {
            return isRestrictedIpv4(Arrays.copyOfRange(bytes, 12, 16));
        }
        if (is6to4(bytes)) {
            return isRestrictedIpv4(Arrays.copyOfRange(bytes, 2, 6));
        }
        int b0 = bytes[0] & 0xff;
        int b1 = bytes[1] & 0xff;
        int b2 = bytes[2] & 0xff;
        int b3 = bytes[3] & 0xff;
        int b4 = bytes[4] & 0xff;
        int b5 = bytes[5] & 0xff;

        // Unique-local (fc00::/7), link-local (fe80::/10), deprecated site-local (fec0::/10)
        if ((b0 & 0xfe) == 0xfc
                || (b0 == 0xfe && (b1 & 0xc0) == 0x80)
                || (b0 == 0xfe && (b1 & 0xc0) == 0xc0)) {
            return true;
        }
        // Teredo (2001::/32), Benchmarking (2001:2::/48), Documentation (2001:db8::/32)
        if (b0 == 0x20 && b1 == 0x01) {
            if ((b2 == 0x00 && b3 == 0x00)
                    || (b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00)
                    || (b2 == 0x0d && b3 == 0xb8)) {
                return true;
            }
        }
        // NAT64 local-use (64:ff9b:1::/48)
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xff && b3 == 0x9b && b4 == 0x00 && b5 == 0x01) {
            return true;
        }
        // Discard-only (100::/64)
        return b0 == 0x01 && b1 == 0x00 && b2 == 0x00 && b3 == 0x00
                && b4 == 0x00 && b5 == 0x00 && (bytes[6] & 0xff) == 0x00 && (bytes[7] & 0xff) == 0x00;
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff;
    }

    private static boolean isIpv4Compatible(byte[] bytes) {
        for (int i = 0; i < 12; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNat64WellKnown(byte[] bytes) {
        return (bytes[0] & 0xff) == 0x00
                && (bytes[1] & 0xff) == 0x64
                && (bytes[2] & 0xff) == 0xff
                && (bytes[3] & 0xff) == 0x9b
                && bytes[4] == 0 && bytes[5] == 0 && bytes[6] == 0 && bytes[7] == 0
                && bytes[8] == 0 && bytes[9] == 0 && bytes[10] == 0 && bytes[11] == 0;
    }

    private static boolean is6to4(byte[] bytes) {
        return (bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x02;
    }
}
