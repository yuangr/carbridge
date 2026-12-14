// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import static dev.carbridge.probe.domain.RtspMessage.Response;

import static dev.carbridge.probe.domain.RtspMessage.ACTIVE_REMOTE;
import static dev.carbridge.probe.domain.RtspMessage.CLIENT_INSTANCE;
import static dev.carbridge.probe.domain.RtspMessage.DACP_ID;
import static dev.carbridge.probe.domain.RtspMessage.MAX_BODY_BYTES;
import static dev.carbridge.probe.domain.RtspMessage.MAX_HEADER_BYTES;
import static dev.carbridge.probe.domain.RtspMessage.QUALIFIER_PLIST;
import static dev.carbridge.probe.domain.RtspMessage.RTSP_VERSION;
import static dev.carbridge.probe.domain.RtspMessage.USER_AGENT;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * RTSP response reader split from {@link RtspMessage}; returns {@link RtspMessage.Response}.
 * Body is a verbatim copy; framing limits and parse behavior are unchanged.
 */
final class RtspResponseReader {
    public static Response readResponse(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int b;
        int matches = 0;
        // Search for CRLFCRLF (\r\n\r\n) or LFLF (\n\n)
        while ((b = in.read()) != -1) {
            headerBuf.write(b);
            if (headerBuf.size() > MAX_HEADER_BYTES) {
                throw new IOException("RTSP header limit exceeded (" + MAX_HEADER_BYTES + " bytes)");
            }
            if (b == '\n') {
                byte[] raw = headerBuf.toByteArray();
                int len = raw.length;
                if (len >= 4 && raw[len - 4] == '\r' && raw[len - 3] == '\n' && raw[len - 2] == '\r' && raw[len - 1] == '\n') {
                    matches = 4;
                    break;
                } else if (len >= 2 && raw[len - 2] == '\n' && raw[len - 1] == '\n') {
                    matches = 2;
                    break;
                }
            }
        }
        if (matches == 0) throw new EOFException("RTSP stream ended before header completion");

        byte[] headerBytes = headerBuf.toByteArray();
        String headerText = new String(headerBytes, 0, headerBytes.length - matches, StandardCharsets.UTF_8);
        String[] lines = headerText.split("\r?\n");
        if (lines.length == 0 || lines[0].isEmpty()) throw new IOException("Empty RTSP response");

        // Status line: RTSP/1.0 200 OK or HTTP/1.1 200 OK
        String statusLine = lines[0].trim();
        String[] parts = statusLine.split("\\s+", 3);
        if (parts.length < 2 || (!parts[0].startsWith("RTSP/") && !parts[0].startsWith("HTTP/"))) {
            throw new IOException("Malformed status line: " + statusLine);
        }
        int code;
        try {
            code = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid RTSP status code: " + parts[1]);
        }
        String msg = parts.length >= 3 ? parts[2] : "";

        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon > 0) {
                String key = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                headers.put(key, value);
            }
        }

        // Read body if Content-Length > 0
        int contentLength = 0;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase("Content-Length")) {
                try { contentLength = Integer.parseInt(entry.getValue().trim()); } catch (NumberFormatException ignored) {}
                break;
            }
        }

        byte[] body = null;
        if (contentLength > 0) {
            if (contentLength > MAX_BODY_BYTES) {
                // Drain stream so connection doesn't desynchronize
                long skipped = 0;
                while (skipped < contentLength) {
                    long n = in.skip(contentLength - skipped);
                    if (n <= 0) {
                        if (in.read() < 0) break;
                        skipped++;
                    } else {
                        skipped += n;
                    }
                }
                throw new IOException("RTSP body exceeds limit: " + contentLength + " > " + MAX_BODY_BYTES);
            }
            body = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(body, read, contentLength - read);
                if (n < 0) throw new EOFException("Premature EOF reading RTSP body (expected " + contentLength + ", got " + read + ")");
                read += n;
            }
        }

        return new Response(code, msg, headers, body);
    }

}
