package com.dignifi.peach;

import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.*;

import java.nio.file.Path;
import java.time.*;
import java.util.concurrent.Callable;

@Command(name = "peach-migration-email-script", mixinStandardHelpOptions = true,
        description = "Validate a single email population. Publication requires --send.")
public final class Main implements Callable<Integer> {
    @Spec CommandLine.Model.CommandSpec spec;
    @Option(names = "--email-type", required = true, description = "${COMPLETION-CANDIDATES}")
    EmailType type;
    @Option(names = "--environment", required = true) String env;
    @Option(names = "--borrowers", required = true) Path borrowers;
    @Option(names = "--charges") Path charges;
    @Option(names = "--notification-date", description = "yyyy-MM-dd (default UTC today)") LocalDate date;
    @ArgGroup(exclusive = true) Mode mode;
    static class Mode {
        @Option(names = "--send") boolean send;
        @Option(names = "--dry-run") boolean dryRun;
    }

    Path root = Path.of("").toAbsolutePath();
    Clock clock = Clock.systemUTC();

    public Integer call() throws Exception {
        if (!env.matches("[a-zA-Z0-9_-]+") || type.queue(env).length() > 80)
            throw new ParameterException(spec.commandLine(), "Invalid environment prefix");
        if (type.usesCharges() && charges == null)
            throw new ParameterException(spec.commandLine(), "--charges required for " + type);
        boolean send = mode != null && mode.send;
        LocalDate effectiveNoticeDate = date == null ? LocalDate.now(clock) : date;
        Batch batch = new Batch(type, env, effectiveNoticeDate, borrowers, charges);
        Runner runner = new Runner(root);
        var log = LoggerFactory.getLogger(Main.class);
        log.info("{} queue={} date={} validated={} errors={} batch={} report={}",
                send ? "SEND" : "DRY RUN", type.queue(env), effectiveNoticeDate,
                batch.notices.size(), batch.problems.size(), batch.key, runner.report);
        return runner.run(batch, send, () -> Publisher.aws(type.queue(env)));
    }

    public static void main(String[] args) {
        int result = new CommandLine(new Main()).setExecutionExceptionHandler((e, cmd, parsed) -> {
            cmd.getErr().println("Execution stopped (" + e.getClass().getSimpleName()
                    + "). Check input files, output permissions and batch state.");
            return 1;
        }).execute(args);
        System.exit(result);
    }
}
