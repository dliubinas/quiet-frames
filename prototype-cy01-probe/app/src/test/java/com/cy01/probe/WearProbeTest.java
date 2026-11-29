package com.cy01.probe;

import android.content.Intent;
import android.widget.TextView;
import android.view.View;
import android.view.ViewGroup;
import java.util.UUID;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class WearProbeTest {
    @Test public void screenAwakeFlagIsScopedToBoundedWearSession() throws Exception {
        Intent intent = new Intent().putExtra("scenario", "wear-probe");
        try (var controller = Robolectric.buildActivity(MainActivity.class, intent).setup()) {
            var activity = controller.get();
            var begin = MainActivity.class.getDeclaredMethod("beginWearSession");
            begin.setAccessible(true);
            begin.invoke(activity);
            int flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            assertTrue((activity.getWindow().getAttributes().flags & flag) != 0);
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofSeconds(180));
            assertEquals(0, activity.getWindow().getAttributes().flags & flag);
            begin.invoke(activity);
            controller.pause().stop();
            assertEquals(0, activity.getWindow().getAttributes().flags & flag);
        }
    }

    @Test public void exactServicePairsExcludeControlCharacteristics() {
        assertEquals(6, WearProbeAllowList.CHARACTERISTIC_SERVICES.size());
        WearProbeAllowList.CHARACTERISTIC_SERVICES.forEach((characteristic, service) -> {
            assertTrue(WearProbeAllowList.allows(service, characteristic));
            assertFalse(WearProbeAllowList.allows(UUID.randomUUID(), characteristic));
        });
        assertFalse(WearProbeAllowList.allows(uuid("ae3a"), uuid("ae3b")));
        assertFalse(WearProbeAllowList.allows(uuid("ae30"), uuid("ae01")));
        assertFalse(WearProbeAllowList.allows(uuid("fee1"), uuid("4a02")));
    }

    @Test public void passiveScreenHasNoQueryCaptureOrAudioControls() {
        Intent intent = new Intent().putExtra("scenario", "wear-probe");
        try (var controller = Robolectric.buildActivity(MainActivity.class, intent).setup()) {
            var root = controller.get().getWindow().getDecorView();
            assertTrue(contains(root, "End wear test"));
            assertTrue(contains(root, "Note: glasses ON"));
            assertFalse(contains(root, "Query battery"));
            assertFalse(contains(root, "Request thumbnail fragment 0 (0xFD)"));
            assertFalse(contains(root, "Arm touch/media-key logger"));
        }
    }

    @Test public void recorderPreservesDistinctChannelsAndRawBoundaries() throws Exception {
        var recorder = ProbeSessionRecorder.open(RuntimeEnvironment.getApplication());
        assertNotNull(recorder);
        recorder.setMtu(517);
        recorder.notification("service-a/char-a", new byte[] {1, 2});
        recorder.notification("service-b/char-b", new byte[] {3});
        recorder.note("WEAR glasses ON");
        recorder.close();
        var lines = Files.readAllLines(recorder.file().toPath());
        assertEquals(4, lines.size());
        assertTrue(lines.get(1).contains("service-a/char-a"));
        assertTrue(lines.get(1).contains("01 02"));
        assertTrue(lines.get(2).contains("service-b/char-b"));
        assertTrue(lines.get(2).contains("03"));
        assertTrue(lines.get(3).contains("WEAR glasses ON"));
    }

    private static boolean contains(View view, String text) {
        if (view instanceof TextView label && label.getText().toString().equals(text)) return true;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++)
            if (contains(group.getChildAt(i), text)) return true;
        return false;
    }
    private static UUID uuid(String id) {
        return UUID.fromString("0000" + id + "-0000-1000-8000-00805f9b34fb");
    }
}
