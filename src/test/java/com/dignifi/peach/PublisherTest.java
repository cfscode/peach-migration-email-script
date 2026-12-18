package com.dignifi.peach;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import picocli.CommandLine;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.http.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import java.nio.charset.StandardCharsets;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PublisherTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final LocalDate date = LocalDate.parse("2026-01-01");
    private final Path people = Path.of("examples/borrowers.csv");
    private final Path charges = Path.of("examples/charges.csv");

    private Path file(String name, String contents) throws IOException {
        return Files.writeString(root.resolve(name), contents);
    }

    @ParameterizedTest
    @EnumSource(EmailType.class)
    void matchesDocumentedEvent(EmailType type) throws Exception {
        var expected = json.readTree(getClass().getResourceAsStream("/events.json")).get(type.ordinal());
        String csv = Files.readString(people).replace(",,https", ",2000-01-01,https");
        if (expected.at("/details/firstName").asText().equals("maya"))
            csv = csv.replace("Maya,Rivera", "maya,rivera");
        Batch batch = new Batch(type, "qa", date, file("in.csv", csv), charges);
        assertTrue(batch.problems.isEmpty(), batch.problems.toString());
        var wrapper = json.readTree(batch.notices.getFirst().body());
        UUID.fromString(wrapper.get("MessageId").asText());
        assertTrue(wrapper.get("Message").isTextual());
        assertEquals(expected, json.readTree(wrapper.get("Message").asText()));
        assertEquals(type == EmailType.STATEMENT_GAP ? "qa-notification-peach-statement-gap-email-triggered"
                : "qa-notification-peach-migration-email-triggered", type.queue("qa"));
    }

    @Test void preservesAgreementAndRejectsBlanks() throws Exception {
        var csv = "applicationId,email,firstName,peachAgreementUrl\n001,a@example.org,A,";
        var input = file("in.csv", csv + "s3://test/doc");
        var batch = new Batch(EmailType.CHANGE_IN_TERMS, "qa", date, input, null);
        assertTrue(batch.notices.getFirst().body().contains("s3://test/doc"));
        assertFalse(new Batch(EmailType.CHANGE_IN_TERMS, "qa", date, file("in.csv", csv), null)
                .problems.isEmpty());
    }

    @Test void ignoresCountedAndSupportsEmptyCollection() throws Exception {
        var header = "applicationId,serviceCenterName,purchaseDate,chargeAmount,counted\n";
        var path = file("c.csv", header + "TEST-1042,\"Shop, Inc\",2025-11-10,15,N\n");
        var batch = new Batch(EmailType.STATEMENT_GAP, "qa", date, people, path);
        assertTrue(batch.notices.getFirst().body().contains("Shop, Inc"));
        assertFalse(batch.notices.getFirst().body().contains("counted"));
        var empty = new Batch(EmailType.ACCOUNT_CLOSURE, "qa", date, people, file("c.csv", header));
        assertTrue(empty.notices.getFirst().body().contains("[]"));
    }

    @Test void rejectsMalformedChargesAndOrphans() throws Exception {
        var c = file("c.csv", Files.readString(charges)
                + "TEST-1042,,2025-01-01,10\nTEST-1042,Shop,2025-02-30,10\n"
                + "TEST-1042,Shop,2025-01-01,abc\nother,Shop,2025-01-01,12\n");
        var batch = new Batch(EmailType.STATEMENT_GAP, "qa", date, people, c);
        assertEquals(4, batch.problems.size());
        assertTrue(batch.problems.getLast().reason().contains("without matching"));
    }

    private static final String TERMS = "applicationId,email,firstName,peachAgreementUrl\n"
            + "001,a@example.org,A,link\n002,b@example.org,B,link\n";

    @Test void invalidBatchNeverCreatesPublisher() throws Exception {
        var p = file("in.csv", TERMS + "001,c@example.org,C,link\n003,A@example.org,D,link\n004,bad,E,link\n");
        var batch = new Batch(EmailType.CHANGE_IN_TERMS, "qa", date, p, null);
        assertEquals(3, batch.problems.size());
        var runner = new Runner(root);
        assertEquals(2, runner.run(batch, true, () -> fail("AWS called")));
        assertTrue(Files.readString(runner.report).contains("Duplicate email"));
        assertFalse(new Batch(EmailType.WELCOME, "qa", date, p, null).problems.isEmpty());
    }

    @Test void resumesOnlyRejectedRequests() throws Exception {
        var batch = new Batch(EmailType.CHANGE_IN_TERMS, "qa", date, file("in.csv", TERMS), null);
        var calls = new AtomicInteger();
        Publisher fake = body -> {
            if (calls.incrementAndGet() == 2) throw SqsException.builder().statusCode(400).build();
            return "sqs-1";
        };
        assertEquals(1, new Runner(root).run(batch, true, () -> fake));
        var resume = new Runner(root);
        assertEquals(0, resume.run(batch, true, () -> fake));
        assertEquals(3, calls.get());
        assertTrue(Files.readString(resume.report).contains("SKIPPED,sqs-1"));
    }

    @Test void interruptionAndTimeoutNeverReplay() throws Exception {
        var batch = new Batch(EmailType.CHANGE_IN_TERMS, "qa", date, file("in.csv", TERMS), null);
        assertThrows(AssertionError.class, () -> new Runner(root).run(batch, true,
                () -> body -> { throw new AssertionError("simulated shutdown"); }));
        var calls = new AtomicInteger();
        Publisher timeout = body -> { calls.incrementAndGet(); throw new IllegalStateException(); };
        for (int n = 0; n < 2; n++) {
            var run = new Runner(root);
            assertEquals(1, run.run(batch, true, () -> timeout));
            assertEquals(2, Files.readAllLines(run.report).stream().filter(s -> s.contains("UNCERTAIN")).count());
        }
        assertEquals(1, calls.get());
    }

    @Test void offlineDefaultAndExclusiveFlags() throws Exception {
        var main = new Main();
        main.root = root;
        main.clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        var cli = new CommandLine(main).setErr(new PrintWriter(Writer.nullWriter()));
        var args = new String[]{"--environment","qa","--borrowers",people.toString(),"--email-type","WELCOME"};
        assertEquals(0, cli.execute(args));
        assertFalse(Files.exists(root.resolve(".peach-state")));
        assertEquals(2, cli.execute("--environment","qa","--borrowers",people.toString(),
                "--email-type","WELCOME","--send","--dry-run"));
        assertEquals(2, cli.execute("--environment","qa","--borrowers",people.toString(),
                "--email-type","STATEMENT_GAP"));
    }

    private String checksum(String request) throws IOException {
        String body = json.readTree(request).get("MessageBody").asText();
        try {
            var digest = java.security.MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(digest.digest(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    @Test void sdkResolvesQueueAndTransmitsEnvelopeOffline() throws Exception {
        List<String> requests = new ArrayList<>();
        String url = "https://sqs.us-west-2.amazonaws.com/123456789012/qa-notification-peach-migration-email-triggered";
        var http = new SdkHttpClient() {
            public void close() {}
            public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
                return new ExecutableHttpRequest() {
                    public void abort() {}
                    public HttpExecuteResponse call() throws IOException {
                        try (var stream = request.contentStreamProvider().orElseThrow().newStream()) {
                            requests.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                        }
                        var response = requests.size() == 1 ? Map.of("QueueUrl", url) : Map.of(
                                "MessageId", "fake-id", "MD5OfMessageBody", checksum(requests.getLast()));
                        return HttpExecuteResponse.builder()
                                .response(SdkHttpResponse.builder().statusCode(200).build())
                                .responseBody(AbortableInputStream.create(new ByteArrayInputStream(
                                        json.writeValueAsBytes(response)))).build();
                    }
                };
            }
        };
        var client = SqsClient.builder().region(Region.US_WEST_2).httpClient(http)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("fake", "fake")))
                .build();
        var batch = new Batch(EmailType.WELCOME, "qa", date, people, null);
        String message = batch.notices.getFirst().body();
        try (var publisher = Publisher.connect(client, batch.type.queue("qa"))) {
            assertEquals("fake-id", publisher.send(message));
        }
        assertEquals(2, requests.size());
        assertEquals(batch.type.queue("qa"), json.readTree(requests.getFirst()).get("QueueName").asText());
        assertEquals(message, json.readTree(requests.getLast()).get("MessageBody").asText());
    }
}
