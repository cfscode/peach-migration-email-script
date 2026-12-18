package com.dignifi.peach;

public enum EmailType {
    CHANGES_ARE_COMING("PEACH_MIGRATION_CHANGES_ARE_COMING_EMAIL_TRIGGERED"),
    CHANGE_IN_TERMS("PEACH_MIGRATION_CHANGE_IN_TERMS_EMAIL_TRIGGERED"),
    WELCOME("PEACH_MIGRATION_WELCOME_EMAIL_TRIGGERED"),
    CREDIT_MISREPORTING_ZERO_BALANCE("PEACH_MIGRATION_CREDIT_MISREPORTING_ZERO_BALANCE_EMAIL_TRIGGERED"),
    CREDIT_MISREPORTING_NON_ZERO_BALANCE("PEACH_MIGRATION_CREDIT_MISREPORTING_NON_ZERO_BALANCE_EMAIL_TRIGGERED"),
    ACCOUNT_CLOSURE("PEACH_MIGRATION_NOTICE_OF_ACCOUNT_CLOSURE_EMAIL_TRIGGERED"),
    STATEMENT_GAP("STATEMENT_GAP_NOTICE_TRIGGERED");

    final String eventType;

    EmailType(String eventType) {
        this.eventType = eventType;
    }

    boolean usesCharges() {
        return this == ACCOUNT_CLOSURE || this == STATEMENT_GAP;
    }

    String queue(String environment) {
        return environment + (this == STATEMENT_GAP
                ? "-notification-peach-statement-gap-email-triggered"
                : "-notification-peach-migration-email-triggered");
    }
}
