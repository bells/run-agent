package cn.watsonzhu.runagent.marathon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;

/** Local store for validated public facts. The official podium data has its own store. */
final class MarathonFactStore implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(MarathonFactStore.class);
    private static final int MAX_ROWS = 4096;

    private final Path directory;
    private final Clock clock;
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), Thread.ofPlatform().daemon().name("marathon-fact-writer").factory());
    private boolean initialized;

    MarathonFactStore(Path directory, Clock clock) {
        this.directory = directory.toAbsolutePath().normalize();
        this.clock = clock;
    }

    Lookup read(Query query) {
        var sources = new ArrayList<Source>();
        var findings = new ArrayList<Finding>();
        try (Connection connection = open();
             var statement = connection.prepareStatement("""
                     SELECT fact, value, race, event_date, url, published, title, quote
                     FROM marathon_facts WHERE scope IN (?, ?) AND expires > ?
                     ORDER BY published DESC, checked DESC, url, fact LIMIT 96
                     """)) {
            statement.setString(1, query.storageKey());
            // Daily reports cover all projects. select() still binds the requested project to the result statement.
            statement.setString(2, query.kind() == Kind.ATHLETE_RESULT ? query.storageKey(null) : query.storageKey());
            statement.setLong(3, clock.millis());
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var url = MarathonUpdatesClient.sourceUrl(rows.getString("url"));
                    if (url == null) continue;
                    var fact = Fact.valueOf(rows.getString("fact"));
                    if (fact.kind != query.kind()) continue;
                    String quote = rows.getString("quote");
                    String eventDate = rows.getString("event_date");
                    LocalDate date = eventDate.isEmpty() ? null : LocalDate.parse(eventDate);
                    if (query.from() != null && (date == null || date.isBefore(query.from()) || date.isAfter(query.to()))) continue;
                    findings.add(new Finding(sources.size(), fact, rows.getString("value"), rows.getString("race"),
                            date, quote));
                    sources.add(new Source(rows.getString("title"), url, LocalDate.parse(rows.getString("published")), quote));
                }
            }
        } catch (SQLException | IOException | RuntimeException failure) {
            LOG.warn("marathon_facts status=READ_UNAVAILABLE");
        }
        return new Lookup(List.copyOf(sources), List.copyOf(findings));
    }

    void remember(Query query, List<Supported> evidence) {
        var dated = evidence.stream().filter(item -> item.source().publishedAt() != null).toList();
        if (dated.isEmpty()) return;
        try {
            writer.execute(() -> write(query, dated));
        } catch (RejectedExecutionException failure) {
            LOG.warn("marathon_facts status=WRITE_QUEUE_UNAVAILABLE");
        }
    }

    private void write(Query query, List<Supported> evidence) {
        long now = clock.millis();
        Duration ttl = switch (query.kind()) {
            case RACE_REPORT, CALENDAR, BRIEFING, ATHLETE, LINEUP -> Duration.ofHours(6);
            case ATHLETE_RESULT -> Duration.ofDays(2);
            case REGISTRATION, COURSE, SCHEDULE -> Duration.ofDays(7);
        };
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try (var insert = connection.prepareStatement("""
                    INSERT INTO marathon_facts(scope, fact, value, race, event_date, url, published, title, quote, checked, expires)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(scope, fact, value, race, event_date, url) DO UPDATE SET
                         published=excluded.published, title=excluded.title, quote=excluded.quote,
                         checked=excluded.checked, expires=excluded.expires
                    """);
                 var expire = connection.prepareStatement("DELETE FROM marathon_facts WHERE expires <= ?");
                 var bound = connection.prepareStatement("""
                         DELETE FROM marathon_facts WHERE rowid IN (
                             SELECT rowid FROM marathon_facts ORDER BY checked DESC, rowid DESC LIMIT -1 OFFSET ?)
                         """)) {
                for (var item : evidence) {
                    var fact = item.finding();
                    var source = item.source();
                    insert.setString(1, query.storageKey());
                    insert.setString(2, fact.fact().name());
                    insert.setString(3, normalize(fact.value()));
                    insert.setString(4, normalize(fact.race()));
                    insert.setString(5, fact.date() == null ? "" : fact.date().toString());
                    insert.setString(6, source.url().toASCIIString());
                    insert.setString(7, source.publishedAt().toString());
                    insert.setString(8, source.title());
                    insert.setString(9, normalize(fact.quote()));
                    insert.setLong(10, now);
                    insert.setLong(11, now + ttl.toMillis());
                    insert.addBatch();
                }
                insert.executeBatch();
                expire.setLong(1, now);
                expire.executeUpdate();
                bound.setInt(1, MAX_ROWS);
                bound.executeUpdate();
                connection.commit();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            }
        } catch (SQLException | IOException | RuntimeException failure) {
            LOG.warn("marathon_facts status=WRITE_UNAVAILABLE");
        }
    }

    private synchronized Connection open() throws IOException, SQLException {
        if (!initialized) Files.createDirectories(directory);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("facts.sqlite"));
        try (var statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=300");
            if (!initialized) {
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS marathon_facts(
                            scope TEXT NOT NULL, fact TEXT NOT NULL, value TEXT NOT NULL, race TEXT NOT NULL,
                            event_date TEXT NOT NULL, url TEXT NOT NULL, published TEXT NOT NULL, title TEXT NOT NULL,
                            quote TEXT NOT NULL, checked INTEGER NOT NULL, expires INTEGER NOT NULL,
                            PRIMARY KEY(scope, fact, value, race, event_date, url)
                        )
                        """);
                initialized = true;
            }
            return connection;
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
    }

    @Override
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(2, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException failure) {
            writer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
