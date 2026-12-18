# Peach migration email publisher

Run one notification type per borrower CSV. This Java 21 command validates the whole batch,
builds Drivetrain events and publishes SNS-compatible envelopes directly to SQS.
Notification Service handles Postmark delivery. A successful SQS response only confirms submission.

## Build and preview

Use a JDK 21 installation and the included Gradle 8.8 wrapper. In PowerShell, run from the project root.

```powershell
.\gradlew.bat build
$jar = 'build/dist/peach-migration-email-script.jar'
java -jar $jar --help
java -jar $jar --environment qa --email-type WELCOME --borrowers examples/borrowers.csv
java -jar $jar --environment qa --email-type ACCOUNT_CLOSURE --borrowers examples/borrowers.csv --charges examples/charges.csv --notification-date 2026-01-01 --dry-run
```

The default is an offline dry run. It builds the messages in memory and writes validation results
without contacting AWS. The examples are fictional. Keep real CSVs, reports and state private.
Use a working directory with restricted access and run from that directory consistently.

## Inputs

Use UTF-8 CSVs with a header. Match column names exactly. Quote fields containing commas,
double quotes or line breaks using standard CSV escaping. Extra columns are ignored.
Keep IDs and ZIP codes as text. Use ISO dates (`yyyy-MM-dd`) and decimal amounts with a period,
at most two decimal places and no currency symbols. The batch and serialized messages must fit in memory.

Pass `--borrowers`, `--environment` (the deployed queue prefix) and one `--email-type`.
Every row requires a unique `applicationId`, a unique recipient `email` (case insensitive)
and `firstName`. Each of the following rows lists additional requirements.

| Email type | Additional data |
| --- | --- |
| `CHANGES_ARE_COMING` | Address |
| `CHANGE_IN_TERMS` | Nonblank `peachAgreementUrl` |
| `WELCOME` | Address |
| `CREDIT_MISREPORTING_ZERO_BALANCE` | Address |
| `CREDIT_MISREPORTING_NON_ZERO_BALANCE` | Address |
| `ACCOUNT_CLOSURE` | Address, statement fields and charges file |
| `STATEMENT_GAP` | Statement fields and charges file |

- Address includes `lastName`, `street`, `city`, `state`, `zipCode` and optional `secondary`.
- Statement fields are `lastAccurateVerventStatementDate`, `upcomingStatementDate`, `remigrationDate`,
  `errorBalance`, `sumPayments` and `accurateBalance`.
- Use `--notification-date` to override the UTC date at startup. The CSV's `notificationDate` is ignored.
  The service calculates the effective date for advance notices. Statement Gap omits the notice date
  and application ID from the event, using the ID locally to join charges.
- Agreement values pass through unchanged, including `s3://` URIs. Confirm recipient access separately.
  The script neither signs links nor tests their accessibility.
- Choose the credit reporting population in advance. The script uses the selected type for every row.

### Charges

**Pre-filter the charges file before running.** Every row is included even if `counted` is N.
For Closure and Statement Gap, provide `--charges` with exactly these four required fields
in any order. Extra columns are ignored.

```csv
applicationId,serviceCenterName,purchaseDate,chargeAmount
TEST-1042,Oak Auto,2025-12-08,20.50
```

Each application must exist in the borrower file. Zero or more purchases per borrower are allowed,
including a header-only file for a batch without purchases. Purchase order is preserved.
Other email types ignore the charges file.

## Publishing

Review the preview report and verify the AWS account, region, environment and recipient list.
Configure credentials through the AWS SDK default chain, for example with `AWS_PROFILE`.
Set `AWS_REGION` if the target region differs from `us-west-2`. Grant `sqs:GetQueueUrl`
and `sqs:SendMessage` on the target queue. Use an isolated test inbox for the first QA run.

To publish, specify `--send` in place of `--dry-run`. The flags are mutually exclusive.
Pin the notice date when resuming, including for Statement Gap.
The six migration types use `<env>-notification-peach-migration-email-triggered`.
Statement Gap uses `<env>-notification-peach-statement-gap-email-triggered`.
The producer sends one SQS message per borrower with a UUID `MessageId` and a serialized
`Message` containing `eventType` and `details`. SDK retries are disabled.

## Reports and recovery

Check the logged report path under `reports/`. Exit 0 means validation or submission succeeded,
2 indicates invalid arguments or input data, and 1 indicates an operational failure or uncertain outcome.
The report includes the application ID, email type, status, SQS message ID, error and UTC timestamp.

| Status | Meaning |
| --- | --- |
| VALIDATED | Passed row validation. No message sent. Any validation error blocks the batch. |
| FAILED | Invalid input, queue lookup failure or rejected request. Review the error. |
| PUBLISHED | SQS returned a message ID. Verify actual delivery in Postmark. |
| SKIPPED | A previous attempt already recorded SQS acceptance. |
| UNCERTAIN | An interrupted send or missing acknowledgement requires manual review. |

Real sends lock a directory in `.peach-state/<batch-hash>/` and persist a pending marker
before each submission. The key includes environment, type, resolved date and SHA-256 digests
of the relevant file bytes. Keep the same working directory, AWS account, region, arguments,
file contents and state to resume. Rerun the same command to retry rejected rows.
Changes to input bytes or date create a different batch and can cause duplicates.
Local state does not coordinate separate machines or prevent SQS redelivery.

For an uncertain row, reconcile service logs and Postmark activity before any retry.
The state filename is the SHA-256 digest of the trimmed UTF-8 application ID in lowercase hex.
Leave unresolved markers in place. If acceptance is ruled out, prepare a separate reviewed
batch containing only confirmed unsent rows and their matching charges. Never replay the
whole file with a new batch key just to recover one row.
