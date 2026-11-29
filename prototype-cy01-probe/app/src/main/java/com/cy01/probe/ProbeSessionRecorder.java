package com.cy01.probe;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import com.cy01.fixtures.DeviceInfo;
import com.cy01.fixtures.PhoneInfo;
import com.cy01.fixtures.Provenance;
import com.cy01.fixtures.RecordedSessionEncoder;
import com.cy01.fixtures.SessionMeta;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Writes a live probe session to NDJSON so it can be replayed offline.
 *
 * Device access is the scarce resource on this project, so the point of this
 * class is that a session leaves behind assets a later change can be tested
 * against without the glasses. It writes through {@link RecordedSessionEncoder},
 * the same encoder the fixtures module uses, so a capture loads straight back
 * through {@code RecordedSessionLoader} rather than through a second,
 * drift-prone copy of the schema.
 *
 * <p>Recording to the app's external files directory lets an authorized
 * operator retrieve the trace with {@code adb pull}.
 *
 * <p>Every write is best-effort. A recording failure must never take down the
 * BLE link: diagnostics are the thing that can be lost, the connection is not.
 * The file is flushed line by line so a session that dies mid-capture still
 * leaves every complete line before the failure loadable.
 */
final class ProbeSessionRecorder {

    /** Raw hex identifiers, matching how the protocol is discussed throughout docs/. */
    static final String NOTIFY_CHAR = "de5bf729";
    static final String WRITE_CHAR = "de5bf72a";

    private static final String APP_VERSION = "0.2-probe";

    private final File file;
    private final BufferedWriter writer;
    private final long startedAtElapsedMs;
    private final String sessionId;

    private boolean broken;
    private boolean metaWritten;
    private String deviceName = "unknown";
    private String firmware = "unknown";
    private int mtu = DEFAULT_MTU;

    /** ATT default before any negotiation. */
    private static final int DEFAULT_MTU = 23;

    private ProbeSessionRecorder(File file, BufferedWriter writer, String sessionId) {
        this.file = file;
        this.writer = writer;
        this.sessionId = sessionId;
        this.startedAtElapsedMs = SystemClock.elapsedRealtime();
    }

    /**
     * Opens a new session file, or returns null if it cannot be created.
     *
     * <p>Returning null rather than throwing keeps the caller's happy path free
     * of recording concerns — the probe stays usable with recording unavailable.
     */
    static ProbeSessionRecorder open(Context context) {
        try {
            String sessionId = timestamp();
            File root = new File(context.getExternalFilesDir(null), "sessions");
            File directory = new File(root, sessionId);
            if (!directory.isDirectory() && !directory.mkdirs()) {
                return null;
            }
            File target = new File(directory, "session.ndjson");
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(target, true), StandardCharsets.UTF_8));
            return new ProbeSessionRecorder(target, writer, sessionId);
        } catch (Exception exception) {
            return null;
        }
    }

    File file() {
        return file;
    }

    /**
     * Records what the meta line will say. Safe to call more than once before
     * the first event is emitted.
     */
    void describeDevice(String name, String firmwareVersion) {
        if (name != null) {
            this.deviceName = name;
        }
        if (firmwareVersion != null) {
            this.firmware = firmwareVersion;
        }
    }

    /**
     * Records the negotiated ATT MTU.
     *
     * Not optional in the schema: frame splitting depends on it, so a capture
     * without it cannot be trusted to reproduce. The meta line is written
     * lazily at the first event precisely so this can arrive first.
     */
    void setMtu(int negotiatedMtu) {
        if (negotiatedMtu > 0) {
            this.mtu = negotiatedMtu;
        }
    }

    /** Raw notification bytes, recorded before any decoding so malformed frames survive. */
    void notification(byte[] bytes) {
        notification(NOTIFY_CHAR, bytes);
    }

    void notification(String characteristic, byte[] bytes) {
        if (bytes == null) {
            return;
        }
        emit(RecordedSessionEncoder.INSTANCE.notifyLine(elapsed(), characteristic, bytes));
    }

    /** Outgoing command bytes. Recording writes is what makes a capture a regression test. */
    void write(byte[] bytes) {
        if (bytes == null) {
            return;
        }
        emit(RecordedSessionEncoder.INSTANCE.writeLine(elapsed(), WRITE_CHAR, bytes));
    }

    void gatt(String event, Integer status, Integer state) {
        emit(RecordedSessionEncoder.INSTANCE.gattLine(elapsed(), event, status, state));
    }

    /**
     * An operator annotation, e.g. "pressed top button once".
     *
     * Without these a trace is close to useless a few weeks later, because
     * nobody remembers which press produced which packet.
     */
    void note(String text) {
        emit(RecordedSessionEncoder.INSTANCE.noteLine(elapsed(), text));
    }

    synchronized void close() {
        try {
            writer.flush();
            writer.close();
        } catch (Exception ignored) {
            // Nothing useful to do; the session is already on disk line by line.
        }
    }

    private long elapsed() {
        return SystemClock.elapsedRealtime() - startedAtElapsedMs;
    }

    /** The meta line must open the file, and must carry the MTU once it is known. */
    private void ensureMeta() {
        if (metaWritten) {
            return;
        }
        metaWritten = true;
        SessionMeta meta = new SessionMeta(
                1,
                sessionId,
                isoNow(),
                new DeviceInfo(deviceName, firmware),
                new PhoneInfo(Build.MODEL, Build.VERSION.SDK_INT),
                APP_VERSION,
                mtu,
                // HARDWARE unconditionally, and safely so: this recorder is
                // opened from the connect path and only ever sees bytes from a
                // real BluetoothGattCallback. The probe's offline replay button
                // summarises canned packets to the log and never reaches here.
                Provenance.HARDWARE);
        writeLine(RecordedSessionEncoder.INSTANCE.metaLine(meta));
    }

    private synchronized void emit(String line) {
        if (broken) {
            return;
        }
        ensureMeta();
        writeLine(line);
    }

    private void writeLine(String line) {
        if (broken) {
            return;
        }
        try {
            writer.write(line);
            writer.write("\n");
            // Flushed per line rather than buffered: a session that dies partway
            // must still leave every complete line before it loadable.
            writer.flush();
        } catch (Exception exception) {
            // Stop trying, but never propagate — losing the trace is acceptable,
            // dropping the BLE link because of a disk error is not.
            broken = true;
        }
    }

    private static String timestamp() {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        return format.format(new Date());
    }

    private static String isoNow() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }
}
