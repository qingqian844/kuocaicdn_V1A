package com.kuocai.cdn.service;

import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.service.usage.UsageJson;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic Java parser fixtures and actual capture() with a local tracking substitute. */
class NativeBirthClockServiceTest {
    private static final long REFERENCE = Instant.parse("2026-10-18T06:00:00Z").toEpochMilli();

    @Test
    void realChronycTextUsesSecondsPpmAndConservativeMillisecondBracket() {
        long error = NativeBirthClockService.calibrationBoundMs(tracking(),
                REFERENCE + 9900, REFERENCE + 10000, 1000000000L, 1100000000L);
        // 1ms system + 1ms half delay + 3ms dispersion + .005ms skew + 100ms bracket + 2ms quantization.
        assertEquals(108, error);
    }

    @Test
    void crlfAndSignedFastOffsetAreAcceptedWithoutNegativeOrZeroError() {
        String text = tracking("System time", "-0.001 seconds fast of NTP time").replace("\n", "\r\n");
        assertTrue(bound(text, REFERENCE + 10000) >= 6);
        String zero = tracking("System time", "0 seconds slow of NTP time", "Root delay", "0 seconds",
                "Root dispersion", "0 seconds", "Skew", "0 ppm");
        assertTrue(bound(zero, REFERENCE) > 0, "UTC observation quantization is never a fake zero bound");
    }

    @Test
    void calibrationAgeHasExactSixHundredSecondLimitAndRejectsFutureReference() {
        assertTrue(bound(tracking(), REFERENCE + 600000) > 0);
        assertThrows(RuntimeException.class, () -> bound(tracking(), REFERENCE + 600001));
        assertThrows(RuntimeException.class, () -> bound(tracking(), REFERENCE - 1));
    }

    @Test
    void unsynchronizedOrInvalidStratumNeverProducesCalibration() {
        for (String leap : new String[]{"Not synchronised", "Insert second", ""}) {
            assertThrows(RuntimeException.class, () -> bound(tracking("Leap status", leap), REFERENCE), leap);
        }
        for (String stratum : new String[]{"0", "16", "-1", "3.5", "NaN"}) {
            assertThrows(RuntimeException.class, () -> bound(tracking("Stratum", stratum), REFERENCE), stratum);
        }
    }

    @Test
    void duplicateAndMissingRequiredFieldsAreRejected() {
        assertThrows(RuntimeException.class, () -> bound(tracking() + "Stratum : 3\n", REFERENCE));
        assertThrows(RuntimeException.class, () -> bound(tracking().replace("Leap status : Normal\n", ""), REFERENCE));
        assertThrows(RuntimeException.class, () -> bound(tracking().replace("Root delay : 0.002 seconds\n", ""), REFERENCE));
    }

    @Test
    void nonfiniteAndMalformedNumericCalibrationFieldsAreRejected() {
        for (String field : new String[]{"System time", "Root delay", "Root dispersion", "Skew"}) {
            for (String value : new String[]{"NaN seconds", "Infinity seconds", "-Infinity seconds", "not-a-number seconds"}) {
                assertThrows(RuntimeException.class, () -> bound(tracking(field, value), REFERENCE), field + ":" + value);
            }
            String unit = field.equals("Skew") ? "ppm" : field.equals("System time") ? "seconds slow of NTP time" : "seconds";
            assertThrows(RuntimeException.class, () -> bound(tracking(field, "1e999 " + unit), REFERENCE));
        }
        assertThrows(RuntimeException.class, () -> bound(tracking("System time", "61 seconds slow of NTP time"), REFERENCE));
    }

    @Test
    void wrongOrMissingPhysicalUnitsCannotBeTreatedAsValidChronycValues() {
        for (String field : new String[]{"System time", "Root delay", "Root dispersion"}) {
            for (String value : new String[]{"0.001 elephants", "100 milliseconds", "0.001"}) {
                assertThrows(RuntimeException.class, () -> bound(tracking(field, value), REFERENCE), field + ":" + value);
            }
        }
        assertThrows(RuntimeException.class, () -> bound(tracking("Skew", "0.5 seconds"), REFERENCE));
    }

    @Test
    void impossibleReferenceDateMustNotBeSmartNormalizedIntoARealDate() {
        long feb28 = Instant.parse("2026-02-28T06:00:00Z").toEpochMilli();
        assertThrows(RuntimeException.class, () -> bound(
                tracking("Ref time (UTC)", "Sat Feb 30 06:00:00 2026"), feb28));
        assertThrows(RuntimeException.class, () -> bound(
                tracking("Ref time (UTC)", "Sun Oct 18 25:00:00 2026"), REFERENCE));
    }

    @Test
    void backwardsClockAndWallVersusMonotonicStepsAreRejected() {
        assertThrows(RuntimeException.class, () -> NativeBirthClockService.calibrationBoundMs(
                tracking(), REFERENCE, REFERENCE - 1, 1000000000L, 1000000001L));
        assertThrows(RuntimeException.class, () -> NativeBirthClockService.calibrationBoundMs(
                tracking(), REFERENCE, REFERENCE, 1000000000L, 999999999L));
        assertThrows(RuntimeException.class, () -> NativeBirthClockService.calibrationBoundMs(
                tracking(), REFERENCE, REFERENCE + 1000, 1000000000L, 1010000000L));
        assertThrows(RuntimeException.class, () -> NativeBirthClockService.calibrationBoundMs(
                tracking(), REFERENCE, REFERENCE + 100, 1000000000L, 1102000001L));
        assertTrue(NativeBirthClockService.calibrationBoundMs(
                tracking(), REFERENCE, REFERENCE + 100, 1000000000L, 1102000000L) > 0);
    }

    @Test
    void actualCaptureMissingCommandRemainsUnavailableWithoutInventingZeroError() {
        NativeBirthClockService service = new NativeBirthClockService() {
            @Override protected Process startTrackingProcess() throws IOException { throw new IOException("fixture chronyc unavailable"); }
        };
        JSONObject result = service.capture();
        assertUnavailable(result);
        assertFalse(result.containsKey("trackingSha256"));
        assertNotNull(result.getString("issuerEpoch"));
        Long.parseLong(result.getString("beforeMonoNs"));
        Long.parseLong(result.getString("afterMonoNs"));
        assertTrue(result.containsKey("beforeUtcMs") && result.containsKey("afterUtcMs"));
    }

    @Test
    void actualCaptureInvalidTrackingPreservesHashButDoesNotCertifyCalibration() {
        String text = tracking("Leap status", "Not synchronised");
        NativeBirthClockService service = new NativeBirthClockService() {
            @Override protected String tracking() { return text; }
        };
        JSONObject result = service.capture();
        assertUnavailable(result);
        assertEquals(UsageJson.hash(text), result.getString("trackingSha256"));
    }

    @Test
    void actualCapturePreservesInterruptionRatherThanSwallowingCancellation() {
        NativeBirthClockService service = new NativeBirthClockService() {
            @Override protected String tracking() throws Exception { throw new InterruptedException("fixture wait interrupted"); }
        };
        try {
            assertUnavailable(service.capture());
            assertTrue(Thread.currentThread().isInterrupted(), "interrupted process wait must preserve caller cancellation");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void realTrackingReturnsActualProcessBytesAndClosesAllThreeStreams() throws Exception {
        String text = tracking();
        FakeProcess process = new FakeProcess(text.getBytes(StandardCharsets.UTF_8));
        assertEquals(text, withProcess(process).tracking());
        assertEquals(Long.valueOf(2000), process.waitMillis.get(0));
        assertTrue(process.destroyed);
        assertAllStreamsClosed(process);
    }

    @Test
    void realTrackingTimeoutKillsReapsAndLeavesActualCaptureUnavailable() throws Exception {
        FakeProcess direct = new FakeProcess(new byte[0]);
        direct.timeoutFirst = true; direct.alive = true;
        IOException timeout = assertThrows(IOException.class, () -> withProcess(direct).tracking());
        assertEquals("HOST_CLOCK_TIMEOUT", timeout.getMessage());
        assertEquals(Long.valueOf(2000), direct.waitMillis.get(0));
        assertTrue(direct.waitMillis.contains(200L), "still-alive forced process receives bounded reap wait");
        assertTrue(direct.forced > 0);
        assertFalse(direct.alive);
        assertAllStreamsClosed(direct);
        FakeProcess captured = new FakeProcess(new byte[0]);
        captured.timeoutFirst = true; captured.alive = true;
        assertUnavailable(withProcess(captured).capture());
        assertAllStreamsClosed(captured);
    }

    @Test
    void realTrackingNonzeroExitIsNotAcceptedAsClockOutput() {
        FakeProcess process = new FakeProcess(tracking().getBytes(StandardCharsets.UTF_8));
        process.exit = 2;
        IOException failure = assertThrows(IOException.class, () -> withProcess(process).tracking());
        assertEquals("HOST_CLOCK_EXIT", failure.getMessage());
        assertAllStreamsClosed(process);
        assertTrue(process.destroyed);
    }

    @Test
    void realTrackingEnforcesSixteenKiBOutputLimitAndClosesPipes() {
        FakeProcess process = new FakeProcess(new byte[16385]);
        IOException failure = assertThrows(IOException.class, () -> withProcess(process).tracking());
        assertEquals("HOST_CLOCK_OUTPUT_LIMIT", failure.getMessage());
        assertAllStreamsClosed(process);
        assertTrue(process.destroyed);
    }

    @Test
    void realTrackingReadFailureDoesNotLeakOtherProcessStreams() {
        FakeProcess process = new FakeProcess(tracking().getBytes(StandardCharsets.UTF_8));
        process.stdout.fail = true;
        IOException failure = assertThrows(IOException.class, () -> withProcess(process).tracking());
        assertEquals("fixture pipe read failed", failure.getMessage());
        assertAllStreamsClosed(process);
        assertTrue(process.destroyed);
    }

    @Test
    void realProcessWaitInterruptionCleansUpAndPreservesCaptureCallerInterrupt() {
        FakeProcess process = new FakeProcess(new byte[0]);
        process.interruptFirst = true; process.alive = true;
        try {
            assertUnavailable(withProcess(process).capture());
            assertTrue(Thread.currentThread().isInterrupted());
            assertAllStreamsClosed(process);
            assertTrue(process.destroyed);
            assertTrue(process.forced > 0);
        } finally {
            Thread.interrupted();
        }
    }

    private static NativeBirthClockService withProcess(FakeProcess process) {
        return new NativeBirthClockService() {
            @Override protected Process startTrackingProcess() { return process; }
        };
    }

    private static void assertAllStreamsClosed(FakeProcess process) {
        assertTrue(process.stdin.closed, "stdin closed");
        assertTrue(process.stdout.closed, "stdout closed");
        assertTrue(process.stderr.closed, "stderr closed");
    }

    private static final class TrackedInput extends InputStream {
        private final ByteArrayInputStream delegate;
        boolean closed, fail;
        TrackedInput(byte[] data) { delegate = new ByteArrayInputStream(data); }
        @Override public int read() throws IOException { if (fail) throw new IOException("fixture pipe read failed"); return delegate.read(); }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (fail) throw new IOException("fixture pipe read failed");
            return delegate.read(bytes, offset, length);
        }
        @Override public void close() throws IOException { closed = true; delegate.close(); }
    }

    private static final class TrackedOutput extends ByteArrayOutputStream {
        boolean closed;
        @Override public void close() throws IOException { closed = true; super.close(); }
    }

    /** No actual process or sleep; the production tracking()/capture() branches execute unchanged. */
    private static final class FakeProcess extends Process {
        final TrackedInput stdout, stderr = new TrackedInput(new byte[0]);
        final TrackedOutput stdin = new TrackedOutput();
        final List<Long> waitMillis = new ArrayList<>();
        boolean alive, timeoutFirst, interruptFirst, destroyed;
        int exit, forced;
        FakeProcess(byte[] data) { stdout = new TrackedInput(data); }
        @Override public OutputStream getOutputStream() { return stdin; }
        @Override public InputStream getInputStream() { return stdout; }
        @Override public InputStream getErrorStream() { return stderr; }
        @Override public int waitFor() { alive = false; return exit; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            waitMillis.add(unit.toMillis(timeout));
            if (waitMillis.size() == 1 && interruptFirst) throw new InterruptedException("fixture process wait interrupted");
            if (waitMillis.size() == 1 && timeoutFirst) return false;
            if (forced > 0) alive = false;
            return !alive;
        }
        @Override public int exitValue() { if (alive) throw new IllegalThreadStateException(); return exit; }
        @Override public void destroy() { destroyed = true; }
        @Override public Process destroyForcibly() { forced++; return this; }
        @Override public boolean isAlive() { return alive; }
    }

    private static void assertUnavailable(JSONObject result) {
        assertEquals("UNAVAILABLE", result.getString("status"));
        assertNotNull(result.getString("reason"));
        assertFalse(result.getString("reason").isEmpty());
        assertFalse(result.containsKey("errorBoundMs"), "an unavailable clock must not serialize a fake zero");
    }

    private static long bound(String text, long now) {
        return NativeBirthClockService.calibrationBoundMs(text, now, now, 1000000000L, 1000000000L);
    }

    private static String tracking(String... changes) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("Reference ID", "7F7F0101 (fixture)");
        fields.put("Stratum", "3");
        fields.put("Ref time (UTC)", "Sun Oct 18 06:00:00 2026");
        fields.put("System time", "0.001 seconds slow of NTP time");
        fields.put("Last offset", "-0.000001 seconds");
        fields.put("Root delay", "0.002 seconds");
        fields.put("Root dispersion", "0.003 seconds");
        fields.put("Skew", "0.5 ppm");
        fields.put("Leap status", "Normal");
        for (int i = 0; i < changes.length; i += 2) fields.put(changes[i], changes[i + 1]);
        StringBuilder result = new StringBuilder();
        fields.forEach((name, value) -> result.append(name).append(" : ").append(value).append('\n'));
        return result.toString();
    }
}
