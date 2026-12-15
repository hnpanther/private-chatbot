package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.KnowledgeDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/** Validate the local clamd framing and the failure policy without external services. */
class DocumentScanTest {
    @TempDir Path temp;

    @Test
    void validatesIntegrityEvenWithScannerDisabled() throws Exception {
        var storage = new DocumentStorageService(temp.toString());
        var doc = store(storage);
        var scan = new DocumentScanService(storage);
        ReflectionTestUtils.setField(scan,"host","127.0.0.1");
        assertThat(scan.enabled()).isFalse();
        scan.verify(doc);
        doc.setSha256("invalid");
        assertThatExceptionOfType(DocumentScanService.Rejected.class).isThrownBy(() -> scan.verify(doc));
    }

    private KnowledgeDocument store(DocumentStorageService storage) throws Exception {
        storage.initStorageDirectory();
        var file = storage.store("sample.txt",new ByteArrayInputStream(new byte[]{1,2,3}));
        var doc = new KnowledgeDocument();
        doc.setStoredPath(file.storedRelativePath());
        doc.setSha256(file.sha256Hex());
        doc.setFileSize(3);
        return doc;
    }

    @Test
    void scannerMustExplicitlyAcceptTheCompleteFile() throws Exception {
        var storage = new DocumentStorageService(temp.toString());
        var doc = store(storage);
        var scan = new DocumentScanService(storage);
        ReflectionTestUtils.setField(scan,"host","127.0.0.1");
        ReflectionTestUtils.setField(scan,"enabled",true);
        try (var server = new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setSoTimeout(3000);
            ReflectionTestUtils.setField(scan,"port",server.getLocalPort());
            for (String reply : new String[]{"stream: OK\0","stream: Test FOUND\0","stream: OK"}) {
                var response = executor.submit(() -> {
                    try (var socket = server.accept()) {
                        socket.setSoTimeout(3000);
                        var input = new DataInputStream(socket.getInputStream());
                        assertThat(input.readNBytes(10)).isEqualTo("zINSTREAM\0".getBytes());
                        assertThat(input.readInt()).isEqualTo(3);
                        assertThat(input.readNBytes(3)).containsExactly(1,2,3);
                        assertThat(input.readInt()).isZero();
                        socket.getOutputStream().write(reply.getBytes());
                    }
                    return true;
                });
                if (reply.endsWith("OK\0")) scan.verify(doc);
                else if (reply.contains("FOUND")) assertThatExceptionOfType(DocumentScanService.Rejected.class)
                        .isThrownBy(() -> scan.verify(doc));
                else assertThatIOException().isThrownBy(() -> scan.verify(doc));
                assertThat(response.get(5,TimeUnit.SECONDS)).isTrue();
            }
        }
    }
}
