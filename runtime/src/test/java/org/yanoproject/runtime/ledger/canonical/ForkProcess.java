package org.yanoproject.runtime.ledger.canonical;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.fail;

/** Run a fork fixture in a disposable JVM so halting it leaves the database open. */
public final class ForkProcess {
    private ForkProcess() {}

    public static void interrupt(Class<?> worker, Path dir, String phase, int expected) throws Exception {
        var log = dir.resolveSibling(phase + ".log");
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var classpath = System.getProperty("yano.test.runtime-classpath", System.getProperty("java.class.path"));
        var child = new ProcessBuilder(java.toString(), "-Xmx512m", "-XX:ActiveProcessorCount=2",
                "-cp", classpath, worker.getName(), dir.toString(), phase)
                .directory(dir.getParent().toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            if (!child.waitFor(90, TimeUnit.SECONDS))
                fail("Child timed out during " + phase + "\n" + Files.readString(log));
            if (child.exitValue() != expected)
                fail("Child exit " + child.exitValue() + " during " + phase + "\n" + Files.readString(log));
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }
}
