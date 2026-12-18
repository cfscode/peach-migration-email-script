package com.dignifi.peach;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.csv.*;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class Batch {
    record Notice(String applicationId, String body) {}
    record Problem(String applicationId, String reason) {}

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@,;<>]+@[^\\s@,;<>]+\\.[^\\s@,;<>]+$");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CSVFormat CSV = CSVFormat.RFC4180.builder()
            .setHeader().setSkipHeaderRecord(true).setIgnoreEmptyLines(true)
            .setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW).get();
    private static final List<String> ADDRESS = List.of("lastName", "street", "city", "state", "zipCode");
    private static final List<String> DATES = List.of("lastAccurateVerventStatementDate",
            "upcomingStatementDate", "remigrationDate");
    private static final List<String> MONEY = List.of("errorBalance", "sumPayments", "accurateBalance");

    final List<Problem> problems = new ArrayList<>();
    final List<Notice> notices = new ArrayList<>();
    final EmailType type;
    final String key;
    private final LocalDate date;
    private final Map<String, List<Map<String, Object>>> charges = new LinkedHashMap<>();
    private final Set<String> applications = new HashSet<>();
    private final Set<String> emails = new HashSet<>();

    Batch(EmailType type, String env, LocalDate date, Path borrowers, Path chargeFile) throws IOException {
        this.type = type;
        this.date = date;
        byte[] people = Files.readAllBytes(borrowers);
        byte[] purchases = type.usesCharges() ? Files.readAllBytes(chargeFile) : new byte[0];
        key = hash((env + "|" + type + "|" + date + "|" + hash(people) + "|" + hash(purchases))
                .getBytes(StandardCharsets.UTF_8));

        var fields = new ArrayList<>(List.of("applicationId", "email", "firstName"));
        if (type.usesCharges()) {
            read(purchases, "charges", List.of("applicationId", "serviceCenterName", "purchaseDate",
                    "chargeAmount"), this::addCharge);
            fields.addAll(DATES);
            fields.addAll(MONEY);
        }
        if (type == EmailType.CHANGE_IN_TERMS) fields.add("peachAgreementUrl");
        else if (type != EmailType.STATEMENT_GAP) fields.addAll(ADDRESS);
        read(people, "borrowers", fields, this::addBorrower);
        if (applications.isEmpty()) problems.add(new Problem("", "No borrowers found"));
        for (String id : charges.keySet()) {
            if (!applications.contains(id)) problems.add(new Problem(id, "Charge without matching borrower"));
        }
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private void read(byte[] bytes, String label, List<String> required, Consumer<CSVRecord> process) {
        try (var reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(bytes),
                StandardCharsets.UTF_8.newDecoder()))) {
            reader.mark(1);
            if (reader.read() != '\uFEFF') reader.reset();
            try (CSVParser csv = CSV.parse(reader)) {
                var missing = new ArrayList<>(required);
                missing.removeAll(csv.getHeaderNames());
                if (!missing.isEmpty()) {
                    problems.add(new Problem("", label + " missing columns " + missing));
                    return;
                }
                for (CSVRecord row : csv) {
                    String id = row.isSet("applicationId") ? row.get("applicationId").strip() : "";
                    try {
                        if (!row.isConsistent()) throw new IllegalArgumentException("Unexpected column count");
                        process.accept(row);
                    } catch (IllegalArgumentException e) {
                        problems.add(new Problem(id, label + " record " + row.getRecordNumber() + ": " + e.getMessage()));
                    }
                }
            }
        } catch (IOException | UncheckedIOException | IllegalArgumentException e) {
            problems.add(new Problem("", label + " invalid CSV, encoding or duplicate headers"));
        }
    }

    private static String field(CSVRecord row, String name) {
        String value = row.get(name);
        if (value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value.strip();
    }

    private static String iso(CSVRecord row, String name) {
        try {
            return LocalDate.parse(field(row, name)).toString();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid date " + name);
        }
    }

    private static BigDecimal amount(CSVRecord row, String name) {
        String s = field(row, name);
        if (!s.matches("-?\\d+(\\.\\d{1,2})?")) throw new IllegalArgumentException("Invalid amount " + name);
        return new BigDecimal(s);
    }

    private void addCharge(CSVRecord row) {
        String id = field(row, "applicationId");
        var charge = Map.<String, Object>of("serviceCenterName", field(row, "serviceCenterName"),
                "purchaseDate", iso(row, "purchaseDate"), "chargeAmount", amount(row, "chargeAmount"));
        charges.computeIfAbsent(id, ignored -> new ArrayList<>()).add(charge);
    }

    private void addBorrower(CSVRecord row) {
        String id = field(row, "applicationId");
        if (!applications.add(id)) throw new IllegalArgumentException("Duplicate applicationId");
        String email = field(row, "email");
        if (!EMAIL.matcher(email).matches()) throw new IllegalArgumentException("Invalid email");
        if (!emails.add(email.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("Duplicate email");

        var details = new LinkedHashMap<String, Object>();
        details.put("email", email);
        details.put("firstName", field(row, "firstName"));
        if (type != EmailType.STATEMENT_GAP) {
            details.put("applicationId", id);
            details.put("notificationDate", date.toString());
            if (type == EmailType.CHANGE_IN_TERMS) {
                field(row, "peachAgreementUrl");
                details.put("peachAgreementUrl", row.get("peachAgreementUrl"));
            } else {
                for (String name : ADDRESS) details.put(name, field(row, name));
                details.put("secondary", row.isMapped("secondary") ? row.get("secondary") : "");
            }
        }
        if (type.usesCharges()) {
            for (String name : DATES) details.put(name, iso(row, name));
            for (String name : MONEY) details.put(name, amount(row, name));
            details.put("charges", charges.getOrDefault(id, List.of()));
        }
        try {
            String event = JSON.writeValueAsString(Map.of("eventType", type.eventType, "details", details));
            String body = JSON.writeValueAsString(Map.of("MessageId", UUID.randomUUID(), "Message", event));
            notices.add(new Notice(id, body));
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot serialize event");
        }
    }
}
