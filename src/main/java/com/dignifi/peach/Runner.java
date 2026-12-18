package com.dignifi.peach;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

import static java.nio.file.StandardOpenOption.*;

final class Runner {
    private final Path root;
    final Path report;

    Runner(Path root) {
        this.root = root;
        report = root.resolve("reports").resolve(UUID.randomUUID() + ".csv");
    }

    int run(Batch batch, boolean send, Supplier<Publisher> factory) throws IOException {
        Files.createDirectories(report.getParent());
        try (var out = new CSVPrinter(Files.newBufferedWriter(report, CREATE_NEW), CSVFormat.RFC4180)) {
            out.printRecord("applicationId", "emailType", "status", "sqsMessageId", "errorMessage", "processedAt");
            for (var problem : batch.problems) {
                record(out, problem.applicationId(), batch.type, "FAILED", "", problem.reason());
            }
            if (!batch.problems.isEmpty() || !send) {
                for (var notice : batch.notices) {
                    record(out, notice.applicationId(), batch.type, "VALIDATED", "", "");
                }
                return batch.problems.isEmpty() ? 0 : 2;
            }

            Path state = Files.createDirectories(root.resolve(".peach-state").resolve(batch.key));
            try (var channel = FileChannel.open(state.resolve("batch.lock"), WRITE, CREATE);
                 var lock = channel.tryLock()) {
                if (lock == null) throw new IOException("Batch already running");
                return publish(batch, factory, state, out);
            }
        }
    }

    private int publish(Batch batch, Supplier<Publisher> factory, Path state, CSVPrinter out) throws IOException {
        Publisher publisher;
        try {
            publisher = factory.get();
        } catch (RuntimeException e) {
            for (var notice : batch.notices) {
                record(out, notice.applicationId(), batch.type, "FAILED", "", "Queue lookup failed");
            }
            return 1;
        }
        boolean failed = false;
        try (publisher) {
            for (var notice : batch.notices) {
                String id = notice.applicationId();
                Path file = state.resolve(Batch.hash(id.getBytes(StandardCharsets.UTF_8)));
                if (Files.exists(file)) {
                    String saved = Files.readString(file).strip();
                    if (saved.startsWith("PUBLISHED ") && saved.length() > 10) {
                        record(out, id, batch.type, "SKIPPED", saved.substring(10), "");
                    } else {
                        record(out, id, batch.type, "UNCERTAIN", "", "Review previous attempt before retrying");
                        failed = true;
                    }
                    continue;
                }

                // Persist intent before calling SQS. An interruption must never cause an automatic replay.
                persist(file, "PENDING", CREATE_NEW);
                String messageId;
                try {
                    messageId = publisher.send(notice.body());
                    if (messageId == null || messageId.isBlank()) throw new IllegalStateException();
                } catch (RuntimeException e) {
                    failed = true;
                    if (e instanceof SqsException sqs && sqs.statusCode() >= 400 && sqs.statusCode() < 500
                            && sqs.statusCode() != 408) {
                        Files.delete(file);
                        record(out, id, batch.type, "FAILED", "", "SQS rejected request HTTP " + sqs.statusCode());
                    } else {
                        record(out, id, batch.type, "UNCERTAIN", "", "Check SQS and provider activity before retrying");
                    }
                    continue;
                }
                persist(file, "PUBLISHED " + messageId, TRUNCATE_EXISTING);
                record(out, id, batch.type, "PUBLISHED", messageId, "");
            }
        }
        return failed ? 1 : 0;
    }

    private static void persist(Path file, String value, StandardOpenOption mode) throws IOException {
        try (var channel = FileChannel.open(file, WRITE, mode)) {
            ByteBuffer buffer = StandardCharsets.UTF_8.encode(value);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    private static void record(CSVPrinter out, String id, EmailType type, String status,
                               String messageId, String error) throws IOException {
        out.printRecord(id, type, status, messageId, error, Instant.now());
        out.flush();
    }
}
