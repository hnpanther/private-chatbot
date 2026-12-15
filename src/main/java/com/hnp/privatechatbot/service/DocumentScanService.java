package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.KnowledgeDocument;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.HexFormat;

/** Check the stored object before parsing. An enabled internal clamd must explicitly approve it. */
@Service
@RequiredArgsConstructor
public class DocumentScanService {
    private final DocumentStorageService storage;

    @Value("${app.jobs.clamd-enabled:false}")
    private boolean enabled;
    @Value("${app.jobs.clamd-host:127.0.0.1}")
    private String host = "";
    @Value("${app.jobs.clamd-port:3310}")
    private int port = 3310;

    /** A permanent refusal must never be treated as an infrastructure retry. */
    public static final class Rejected extends IOException {
        Rejected(String reason) { super(reason); }
    }

    /** Return true when the administrator has enabled malware scanning. */
    public boolean enabled() { return enabled; }

    /** Stream bounded frames to an optional internal scanner while verifying the original SHA-256. */
    public void verify(KnowledgeDocument doc) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream file = storage.openStream(doc.getStoredPath()); Socket socket = enabled ? new Socket() : null) {
            DataOutputStream scan = null;
            if (socket != null) {
                if (host.isBlank()) throw new IOException("Missing scanner host");
                socket.connect(new InetSocketAddress(host,port),5000);
                socket.setSoTimeout(60000);
                scan = new DataOutputStream(socket.getOutputStream());
                scan.writeBytes("zINSTREAM\0");
            }
            byte[] buffer = new byte[16384];
            long size = 0;
            for (int n; (n=file.read(buffer)) != -1;) {
                digest.update(buffer,0,n);
                size += n;
                if (scan != null) {
                    scan.writeInt(n);
                    scan.write(buffer,0,n);
                }
            }
            if (size == 0 || size != doc.getFileSize() || (doc.getSha256()!=null
                    && !HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(doc.getSha256()))) {
                throw new Rejected("Invalid stored document");
            }
            if (scan != null) {
                scan.writeInt(0);
                scan.flush();
                String reply = readReply(socket.getInputStream());
                if (reply.endsWith(" FOUND")) throw new Rejected("Scanner rejected document");
                if (!reply.equals("stream: OK")) throw new IOException("Scanner did not confirm clean content");
            }
        }
    }

    /** Reject malformed or truncated scanner responses. */
    private static String readReply(InputStream in) throws IOException {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        while (text.size()<1024) {
            int b = in.read();
            if (b<0) break;
            if (b==0) return text.toString(StandardCharsets.UTF_8);
            text.write(b);
        }
        throw new IOException("Invalid scanner reply");
    }
}
