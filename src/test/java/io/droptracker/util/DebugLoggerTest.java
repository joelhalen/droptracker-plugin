package io.droptracker.util;

import net.runelite.client.util.Filepath;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import io.droptracker.DropTrackerConfig;
import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DebugLoggerTest {

    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private static DebugLogger logger() {
        return new DebugLogger((DropTrackerConfig) Proxy.newProxyInstance(DebugLoggerTest.class.getClassLoader(),
                new Class<?>[]{DropTrackerConfig.class}, (proxy, method, args) ->
                        method.getReturnType() == boolean.class ? (Object) true : null));
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void everySessionGetsItsOwnFile() throws Exception {
        Filepath folder = Filepath.Unchecked.getRooted(temp.getRoot().toPath());
        File logs = new File(temp.getRoot(), "logs");
        DebugLogger logger = logger();
        for (String message : new String[]{"one", "two", "three"}) {
            logger.open(folder);
            DebugLogger.log(message);
            logger.close();
        }
        String now = read(new File(logs, "droptracker.log"));
        assertTrue(now.contains("three"));
        assertFalse(now.contains("two"));
        // The first two ended within the same second or so, and both are kept.
        File[] old = logs.listFiles((dir, name) -> !name.equals("droptracker.log"));
        assertEquals(2, old.length);
        String both = read(old[0]) + read(old[1]);
        assertTrue(Arrays.toString(old), both.contains("one") && both.contains("two"));
    }

    @Test
    public void withoutAFolderNothingIsWritten() {
        DebugLogger logger = logger();
        logger.open(null);
        DebugLogger.log("lost");
        logger.close();
        assertEquals(0, temp.getRoot().list().length);
    }
}
