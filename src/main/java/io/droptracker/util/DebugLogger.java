package io.droptracker.util;

import java.io.*;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;

import io.droptracker.DropTrackerConfig;
import javax.inject.Inject;

import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;
import org.jetbrains.annotations.Nullable;

@Slf4j
public class DebugLogger {

    private static final String LOGS_DIR_NAME = "logs";
    private static final String BASE_LOG_FILENAME = "droptracker.log";

    private static volatile DebugLogger activeInstance;

    private final DropTrackerConfig config;
    private final Object writeLock = new Object();
    private volatile boolean sessionHeaderWritten = false;
    private Writer writer;

    @Inject
    public DebugLogger(DropTrackerConfig config) {
        this.config = config;
    }

    /**
     * (Re)open the log for a plugin session, in the plugin's own folder (null:
     * there is none, so nothing is written). RuneLite reuses the plugin object
     * (and this injected logger) across a plugin disable/enable, and shutDown
     * closes the writer, so without reopening here debug logging stayed
     * silently dead until the whole client restarted. Rotates the previous
     * session's file away first. Safe to call when already open.
     */
    public void open(@Nullable Filepath folder) {
        synchronized (writeLock) {
            if (writer == null && folder != null) {
                try {
                    Filepath logs = folder.join(LOGS_DIR_NAME);
                    logs.createDirectories();
                    Filepath file = logs.join(BASE_LOG_FILENAME);
                    try {
                        rotateIfExists(logs, file);
                    } catch (IOException e) {
                        log.debug("Last session's log stays where it is: {}", e.toString());
                    }
                    writer = file.openWriter(StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException e) {
                    // Without a writer, logging is a no-op.
                    log.debug("Could not open the debug log: {}", e.toString());
                }
                sessionHeaderWritten = false;
            }
            activeInstance = this;
        }
    }

    public boolean isEnabled() {
        return config.debugLogging();
    }

    public static void log(String message) {
        DebugLogger instance = activeInstance;
        if (instance == null) {
            return;
        }
        if (!instance.isEnabled()) {
            /* Still forwarding these messages to the default Sl4fj logger;
                since we use the DebugLogger throughout as an alternative in our plugin
            */
            log.debug(message);
            return;
        }
        log.debug("DebugLogger message: " + message);
        instance.ensureSessionHeader();
        instance.writeLine(message);
    }

    private void ensureSessionHeader() {
        if (sessionHeaderWritten) {
            return;
        }
        synchronized (writeLock) {
            if (sessionHeaderWritten) {
                return;
            }
            writeLine("---- Debug logging enabled for this session ----");
            sessionHeaderWritten = true;
        }
    }

    private void writeLine(String message) {
        synchronized (writeLock) {
            if (writer == null) {
                return;
            }
            try {
                String timestamp = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.now());
                writer.write("[" + timestamp + "] " + message + System.lineSeparator());
                writer.flush();
            } catch (IOException e) {
                // Swallow to avoid impacting game thread; debugging only
            }
        }
    }

    /** Puts the previous session's log away under the time it was last written. */
    private static void rotateIfExists(Filepath folder, Filepath file) throws IOException {
        if (!file.exists()) {
            return;
        }
        String name = "droptracker-" + new SimpleDateFormat("yyyy-MM-dd_HHmmss")
                .format(new Date(file.getLastModifiedTime().toMillis()));
        Filepath target = folder.joinSegment(name + ".log");
        for (int i = 1; target.exists(); i++) {
            target = folder.joinSegment(name + "-" + i + ".log");
        }
        file.moveTo(target);
    }

    public void close() {
        synchronized (writeLock) {
            if (writer != null) {
                try {
                    writer.flush();
                    writer.close();
                } catch (IOException e) {
                    // Ignore on close
                } finally {
                    writer = null;
                }
            }
            if (activeInstance == this) {
                activeInstance = null;
            }
        }
    }
}