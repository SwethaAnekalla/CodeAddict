package com.codeaddict.auth.security;

import com.codeaddict.auth.config.RateLimitProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ClientIpResolver {

    private static final String FORWARDED_FOR_HEADER = "X-Forwarded-For";

    private final List<CidrBlock> trustedProxies;

    public ClientIpResolver(RateLimitProperties properties) {
        List<CidrBlock> blocks = new ArrayList<>();
        for (String entry : properties.getTrustedProxies()) {
            if (entry != null && !entry.isBlank()) {
                blocks.add(parseCidr(entry.trim()));
            }
        }
        this.trustedProxies = List.copyOf(blocks);
    }

    public String resolve(HttpServletRequest request) {
        String peer = parseLiteral(request.getRemoteAddr());
        if (peer == null) {
            peer = request.getRemoteAddr() != null && !request.getRemoteAddr().isBlank()
                    ? request.getRemoteAddr().trim()
                    : "unknown";
        }
        if (!isTrusted(peer)) {
            return peer;
        }

        String header = request.getHeader(FORWARDED_FOR_HEADER);
        if (header == null || header.isBlank()) {
            return peer;
        }

        String[] hops = header.split(",", -1);
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = parseLiteral(hops[i]);
            if (hop == null) {
                return peer;
            }
            if (!isTrusted(hop)) {
                return hop;
            }
        }
        return peer;
    }

    private boolean isTrusted(String ip) {
        if (trustedProxies.isEmpty()) {
            return false;
        }
        byte[] bytes = toBytesQuietly(ip);
        if (bytes == null) {
            return false;
        }
        for (CidrBlock block : trustedProxies) {
            if (block.contains(bytes)) {
                return true;
            }
        }
        return false;
    }

    private static CidrBlock parseCidr(String entry) {
        int slash = entry.indexOf('/');
        if (slash < 0) {
            byte[] network = requireBytes(entry);
            return new CidrBlock(network, network.length * 8);
        }
        if (entry.indexOf('/', slash + 1) >= 0) {
            throw new IllegalArgumentException("Invalid trusted proxy CIDR: " + entry);
        }
        byte[] network = requireBytes(entry.substring(0, slash));
        String prefixText = entry.substring(slash + 1).trim();
        if (prefixText.isEmpty() || !prefixText.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("Invalid trusted proxy CIDR prefix: " + entry);
        }
        int prefix = Integer.parseInt(prefixText);
        if (prefix > network.length * 8) {
            throw new IllegalArgumentException("Trusted proxy CIDR prefix out of range: " + entry);
        }
        return new CidrBlock(network, prefix);
    }

    private static byte[] requireBytes(String text) {
        byte[] bytes = toBytesQuietly(text);
        if (bytes == null) {
            throw new IllegalArgumentException("Invalid IP address literal: " + text);
        }
        return bytes;
    }

    private static String parseLiteral(String raw) {
        byte[] bytes = toBytesQuietly(raw);
        if (bytes == null) {
            return null;
        }
        try {
            return InetAddress.getByAddress(bytes).getHostAddress();
        } catch (UnknownHostException ex) {
            return null;
        }
    }

    private static byte[] toBytesQuietly(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        if (value.isEmpty()) {
            return null;
        }
        if (value.indexOf(':') >= 0) {
            if (!value.matches("[0-9a-fA-F:.]+")) {
                return null;
            }
            try {
                byte[] bytes = InetAddress.getByName(value).getAddress();
                return bytes.length == 16 ? bytes : null;
            } catch (UnknownHostException ex) {
                return null;
            }
        }
        String[] octets = value.split("\\.", -1);
        if (octets.length != 4) {
            return null;
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            String octet = octets[i];
            if (octet.isEmpty() || octet.length() > 3 || !octet.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return null;
            }
            if (octet.length() > 1 && octet.charAt(0) == '0') {
                return null;
            }
            int number = Integer.parseInt(octet);
            if (number > 255) {
                return null;
            }
            bytes[i] = (byte) number;
        }
        return bytes;
    }

    private static final class CidrBlock {
        private final byte[] network;
        private final int prefixBits;

        private CidrBlock(byte[] network, int prefixBits) {
            this.network = network;
            this.prefixBits = prefixBits;
        }

        private boolean contains(byte[] candidate) {
            if (candidate.length != network.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            int remainingBits = prefixBits % 8;
            if (remainingBits == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remainingBits)) & 0xFF;
            return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
