package com.cy01.probe;

import com.cy01.fixtures.RecordedEntry;
import com.cy01.fixtures.RecordedSession;
import com.cy01.protocol.Cy01CommandFactory;
import com.cy01.protocol.Cy01Frame;
import com.cy01.protocol.Cy01FrameAssembler;
import com.cy01.protocol.Cy01Replay;
import com.cy01.protocol.Cy01TrafficSummarizer;

import android.Manifest;
import androidx.core.content.FileProvider;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import android.net.Uri;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainActivity extends Activity {
    private static final int PERMISSION_REQUEST = 1001;
    private static final int MAX_LOG_CHARS = 256 * 1024;
    /**
     * Single logcat tag for everything this probe emits, so a whole session can be
     * followed from the desktop with `adb logcat -s CY01:V` instead of read off the
     * phone screen. Device sessions are the scarce resource here; the on-screen log
     * alone made every one of them slower than it needed to be.
     */
    private static final String LOG_TAG = "CY01";
    /** Larger MTU means fewer fragments, which matters for 0xFD thumbnail transfer. */
    private static final int REQUESTED_MTU = 517;
    /** Bound on fragment chasing, so a missing end marker cannot loop forever. */
    private static final int MAX_THUMBNAIL_FRAGMENTS = 64;
    /**
     * Fixed annotations for the batched device session.
     *
     * A raw trace is close to useless weeks later because nobody remembers which
     * press produced which packet, and typing on a phone with glasses in hand is
     * not realistic -- so the steps are buttons.
     */
    private static final String[] OPERATOR_NOTES = {
            "pressed top button once",
            "double-pressed top button",
            "pressed camera button once",
            "put the glasses on",
            "took the glasses off",
    };
    private static final long COMMAND_WRITE_TIMEOUT_MS = 5_000;
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final UUID CY01_PROTOCOL_SERVICE =
            UUID.fromString("de5bf728-d711-4e47-af26-65e3012a5dc7");
    private static final UUID CY01_PROTOCOL_NOTIFY =
            UUID.fromString("de5bf729-d711-4e47-af26-65e3012a5dc7");
    private static final UUID CY01_PROTOCOL_WRITE =
            UUID.fromString("de5bf72a-d711-4e47-af26-65e3012a5dc7");
    private static final String[] REQUIRED_PERMISSIONS = new String[] {
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.RECORD_AUDIO
    };

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final StringBuilder logBuffer = new StringBuilder();
    private final Set<String> displayedAddresses = new HashSet<>();
    private final ArrayDeque<BluetoothGattDescriptor> descriptorQueue = new ArrayDeque<>();
    private final ArrayDeque<PendingCommand> commandQueue = new ArrayDeque<>();
    private final List<Button> protocolCommandButtons = new ArrayList<>();
    private final Cy01TrafficSummarizer trafficSummarizer = new Cy01TrafficSummarizer(25);
    private final AtomicBoolean microphoneRunning = new AtomicBoolean(false);
    private final AudioDeviceCallback audioDeviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            for (AudioDeviceInfo device : addedDevices) {
                appendLog("AUDIO DEVICE ADDED " + formatAudioDevice(device));
            }
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            for (AudioDeviceInfo device : removedDevices) {
                appendLog("AUDIO DEVICE REMOVED " + formatAudioDevice(device));
            }
        }
    };

    private TextView logView;
    private ScrollView logScroll;
    private LinearLayout discoveredDeviceButtons;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt activeGatt;
    private BluetoothGattCharacteristic protocolWriteCharacteristic;
    private BluetoothGattCharacteristic protocolNotifyCharacteristic;
    private AudioManager audioManager;
    private MediaSession mediaSession;
    private ProbeSessionRecorder recorder;
    /**
     * Reassembles frames that span several notifications.
     *
     * The 0xFD thumbnail response is ~1 KB, so even at MTU 517 it arrives in
     * pieces and the whole-packet decoder rejects every one of them. Feeding the
     * assembler first is what makes those frames readable at all.
     */
    private final Cy01FrameAssembler frameAssembler = new Cy01FrameAssembler();
    private ByteArrayOutputStream thumbnailJpeg;
    private int thumbnailPhotoId = -1;
    private int thumbnailNextFragment;
    /**
     * Requests issued for the current thumbnail.
     *
     * Counted locally and deliberately: an earlier version bounded the chase on
     * the fragment index the device echoed back, which stayed at 0 when there was
     * no photo to send, so the cap never fired and the probe issued 362 requests
     * in 35 seconds. A loop must never be bounded by a value the peer controls.
     */
    private int thumbnailRequests;
    private PendingCommand activeCommand;
    private boolean scanning;
    private boolean protocolReady;
    private boolean protocolSubscriptionFailed;
    private int commandGeneration;
    private boolean wearProbeMode;
    private BluetoothGattDescriptor pendingDescriptor;
    private final Runnable descriptorDeadline = () -> {
        recordNote("SUBSCRIPTION TIMEOUT; ending session without retry");
        closeGatt();
    };
    private final Runnable wearDeadline = () -> {
        recordNote("WEAR SESSION DEADLINE reached (180 seconds); disconnecting");
        closeGatt();
    };

    private record PendingCommand(String name, byte[] packet) {}

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        wearProbeMode = "wear-probe".equals(getIntent().getStringExtra("scenario"));
        BluetoothManager bluetoothManager = getSystemService(BluetoothManager.class);
        bluetoothAdapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        audioManager = getSystemService(AudioManager.class);
        createInterface();
        createMediaSession();
        registerAudioRouteObserver();
        appendLog("CY01 Probe 0.2 started on " + Build.MANUFACTURER + " " + Build.MODEL
                + " (Android API " + Build.VERSION.SDK_INT + ").");
        appendLog("Only allow-listed read-like queries are enabled. Capture, reset, unbind, OTA, and firmware writes are absent.");
    }

    private void createInterface() {
        int padding = Math.round(14 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padding, padding, padding, padding);
        root.setBackgroundColor(Color.rgb(18, 18, 42));

        // The control stack is taller than a phone screen, so it has to scroll on
        // its own. Without this the discovered-device buttons sit below the fold
        // with no way to reach them: the glasses get found and cannot be tapped.
        ScrollView controlsScroll = new ScrollView(this);
        controlsScroll.setFillViewport(true);
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controlsScroll.addView(controls);
        root.addView(controlsScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 3f));

        TextView title = new TextView(this);
        title.setText("CY01 Probe 0.2 - protocol diagnostic");
        title.setTextColor(Color.WHITE);
        title.setTextSize(21);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        controls.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText(wearProbeMode
                ? "Passive wear test. Leave the buttons alone. The test saves raw notifications locally and sends no protocol commands."
                : "Force-stop HeyCyan first. Raw BLE notifications are saved locally, including unsolicited audio packets.");
        subtitle.setTextColor(Color.LTGRAY);
        subtitle.setTextSize(13);
        subtitle.setPadding(0, 4, 0, 10);
        controls.addView(subtitle);

        TextView deviceHeading = new TextView(this);
        deviceHeading.setText("Discovered candidate devices");
        deviceHeading.setTextColor(Color.WHITE);
        deviceHeading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        deviceHeading.setPadding(0, 10, 0, 2);
        controls.addView(deviceHeading);

        discoveredDeviceButtons = new LinearLayout(this);
        discoveredDeviceButtons.setOrientation(LinearLayout.VERTICAL);
        controls.addView(discoveredDeviceButtons);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        controls.addView(actions);

        addButton(actions, "Grant permissions", ignored -> requestRequiredPermissions());
        if (wearProbeMode) {
            addButton(actions, "Scan BLE for 12 seconds", ignored -> startBleScan());
            addButton(actions, "Note: glasses OFF", ignored -> recordNote("WEAR glasses OFF"));
            addButton(actions, "Note: glasses ON", ignored -> recordNote("WEAR glasses ON"));
            addButton(actions, "End wear test", ignored -> {
                recordNote("WEAR owner ended test");
                closeGatt();
            });
        } else {
            addButton(actions, "Replay generated samples (offline)", ignored -> replayGeneratedSamples());
            addButton(actions, "Dump audio routes", ignored -> dumpAudioRoutes());
            addButton(actions, "Scan BLE for 12 seconds", ignored -> startBleScan());
            addButton(actions, "Play short speaker tone", ignored -> playSpeakerTone());
            addButton(actions, "Monitor BT microphone for 5 seconds (not saved)", ignored -> monitorMicrophone());
            addButton(actions, "Arm touch/media-key logger", ignored -> armMediaKeyLogger());
            addButton(actions, "Disarm touch/media-key logger", ignored -> disarmMediaKeyLogger());

            TextView protocolHeading = new TextView(this);
            protocolHeading.setText("Safe CY01 protocol queries (enabled after connection)");
            protocolHeading.setTextColor(Color.WHITE);
            protocolHeading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            protocolHeading.setPadding(0, 10, 0, 2);
            actions.addView(protocolHeading);

            addProtocolButton(actions, "Query battery", "battery", Cy01CommandFactory.batteryQuery());
            addProtocolButton(actions, "Query device information", "device information",
                    Cy01CommandFactory.deviceInfoQuery());
            addProtocolButton(actions, "Query media counts", "media counts",
                    Cy01CommandFactory.mediaCountsQuery());
            addProtocolButton(actions, "Query volume", "volume", Cy01CommandFactory.volumeQuery());
            addProtocolButton(actions, "Request thumbnail fragment 0 (0xFD)", "thumbnail-fragment-0",
                    Cy01CommandFactory.thumbnailFragmentQuery(0));

            TextView notesHeading = new TextView(this);
            notesHeading.setText("Session annotations");
            notesHeading.setTextColor(Color.WHITE);
            notesHeading.setPadding(0, 10, 0, 2);
            actions.addView(notesHeading);
            for (String note : OPERATOR_NOTES) {
                addButton(actions, "Note: " + note, ignored -> recordNote(note));
            }
            addButton(actions, "Share log", ignored -> shareLog());
            addButton(actions, "Clear log", ignored -> clearLog());
        }


        logView = new TextView(this);
        logView.setTextColor(Color.rgb(190, 255, 205));
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);

        logScroll = new ScrollView(this);
        logScroll.setFillViewport(true);
        logScroll.addView(logView);
        root.addView(logScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f));

        setContentView(root);
    }

    private Button addButton(LinearLayout parent, String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(listener);
        parent.addView(button, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return button;
    }

    private void addProtocolButton(LinearLayout parent, String label, String commandName, byte[] packet) {
        Button button = addButton(parent, label,
                ignored -> enqueueSafeQuery(commandName, packet));
        button.setEnabled(false);
        protocolCommandButtons.add(button);
    }

    private boolean hasRequiredPermissions() {
        for (String permission : REQUIRED_PERMISSIONS) {
            if (wearProbeMode && Manifest.permission.RECORD_AUDIO.equals(permission)) continue;
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void requestRequiredPermissions() {
        if (hasRequiredPermissions()) {
            appendLog("Bluetooth scan/connect and microphone permissions are already granted.");
            return;
        }
        requestPermissions(wearProbeMode ? new String[] { Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT } : REQUIRED_PERMISSIONS, PERMISSION_REQUEST);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != PERMISSION_REQUEST) {
            return;
        }
        for (int i = 0; i < permissions.length; i++) {
            String result = grantResults.length > i && grantResults[i] == PackageManager.PERMISSION_GRANTED
                    ? "granted" : "denied";
            appendLog("Permission " + permissions[i] + ": " + result);
        }
    }

    private boolean requirePermissions(String action) {
        if (hasRequiredPermissions()) {
            return true;
        }
        appendLog(action + " requires the Bluetooth and microphone permissions. Tap Grant permissions first.");
        requestRequiredPermissions();
        return false;
    }

    private void startBleScan() {
        if (!requirePermissions("BLE scan")) {
            return;
        }
        if (bluetoothAdapter == null) {
            appendLog("This phone reports no Bluetooth adapter.");
            return;
        }
        if (!bluetoothAdapter.isEnabled()) {
            appendLog("Bluetooth is disabled. Enable it and retry.");
            return;
        }
        if (scanning) {
            appendLog("A BLE scan is already running.");
            return;
        }
        bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        if (bleScanner == null) {
            appendLog("Android did not provide a BLE scanner.");
            return;
        }
        displayedAddresses.clear();
        discoveredDeviceButtons.removeAllViews();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED) {
            appendLog("Bluetooth scan permission disappeared before the scan started.");
            return;
        }
        scanning = true;
        bleScanner.startScan(new ArrayList<>(), settings, scanCallback);
        appendLog("BLE scan started for 12 seconds. Keep the glasses powered on and nearby.");
        mainHandler.postDelayed(this::stopBleScan, 12_000);
    }

    private void stopBleScan() {
        if (!scanning) {
            return;
        }
        scanning = false;
        if (bleScanner != null && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED) {
            bleScanner.stopScan(scanCallback);
        }
        appendLog("BLE scan stopped.");
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            handleScanResult(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult result : results) {
                handleScanResult(result);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            appendLog("BLE scan failed with Android error " + errorCode + ".");
        }
    };

    private void handleScanResult(ScanResult result) {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        BluetoothDevice device = result.getDevice();
        String address = device.getAddress();
        String name = device.getName();
        if (name == null && result.getScanRecord() != null) {
            name = result.getScanRecord().getDeviceName();
        }
        if (name == null) {
            return;
        }
        if (!displayedAddresses.add(address)) {
            return;
        }
        appendLog("BLE advertisement: " + name + " / " + address + " / RSSI " + result.getRssi());
        String upperName = name.toUpperCase(Locale.US);
        if (upperName.contains("CY") || upperName.contains("AM01") || upperName.contains("GLASS")) {
            final String displayName = name;
            runOnUiThread(() -> addDeviceButton(device, displayName, address));
        }
    }

    private void addDeviceButton(BluetoothDevice device, String name, String address) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText("Connect and inspect: " + name + " (" + address + ")");
        button.setOnClickListener(ignored -> connectGatt(device));
        discoveredDeviceButtons.addView(button);
    }

    private void connectGatt(BluetoothDevice device) {
        if (!requirePermissions("BLE connection")) {
            return;
        }
        stopBleScan();
        closeGatt();
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            appendLog("Bluetooth connect permission disappeared before the connection started.");
            return;
        }
        appendLog("Connecting to BLE GATT " + device.getAddress() + " …");
        recorder = ProbeSessionRecorder.open(this);
        if (recorder != null) {
            recorder.describeDevice(device.getName(), null);
            appendLog("Recording session to " + recorder.file().getAbsolutePath());
        } else {
            appendLog("Session recording unavailable; continuing without a trace.");
            if (wearProbeMode) {
                appendLog("The passive wear test requires a trace. Connection cancelled.");
                return;
            }
        }
        if (wearProbeMode) beginWearSession();
        activeGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        if (wearProbeMode && activeGatt == null) closeGatt();
    }

    private void beginWearSession() {
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mainHandler.postDelayed(wearDeadline, 180_000);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (gatt != activeGatt) {
                appendLog("Ignoring state change from a stale GATT connection.");
                return;
            }
            appendLog("GATT state change: status=" + status + ", state=" + profileStateName(newState));
            if (recorder != null && newState != BluetoothProfile.STATE_CONNECTED) {
                recorder.gatt("connectionStateChange", status, newState);
            }
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED) {
                    // MTU first, then discovery. The recorder writes its meta line
                    // lazily at the first event and the MTU is not optional in that
                    // schema, so negotiating afterwards would stamp the default 23
                    // into every fixture this session produces.
                    boolean requested = gatt.requestMtu(REQUESTED_MTU);
                    appendLog("MTU " + REQUESTED_MTU + " requested: " + requested);
                    if (!requested) {
                        // Never let a refused MTU strand the connection: discovery
                        // is what the probe actually needs.
                        boolean started = gatt.discoverServices();
                        appendLog("Service discovery requested: " + started);
                    }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                resetProtocolState();
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            if (gatt != activeGatt) {
                return;
            }
            appendLog("MTU negotiated: " + mtu + " (status=" + status + ")");
            if (recorder != null) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    recorder.setMtu(mtu);
                }
                // First recorded event, so this is what triggers the meta line --
                // by which point the MTU above is already set.
                recorder.gatt("connectionStateChange", BluetoothGatt.GATT_SUCCESS,
                        BluetoothProfile.STATE_CONNECTED);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED) {
                boolean started = gatt.discoverServices();
                appendLog("Service discovery requested: " + started);
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (gatt != activeGatt) {
                return;
            }
            appendLog("Services discovered: status=" + status + ", count=" + gatt.getServices().size());
            resetProtocolState();
            if (status != BluetoothGatt.GATT_SUCCESS) {
                appendLog("CY01 protocol unavailable because service discovery failed.");
                return;
            }
            synchronized (descriptorQueue) {
                for (BluetoothGattService service : gatt.getServices()) {
                    appendLog("SERVICE " + service.getUuid());
                    for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                        int properties = characteristic.getProperties();
                        appendLog("  CHAR " + characteristic.getUuid() + " [" + propertiesToString(properties) + "]");
                        if (wearProbeMode) recordNote("DISCOVERED " + service.getUuid() + "/"
                                + characteristic.getUuid() + " properties=" + propertiesToString(properties));
                    }
                }

                BluetoothGattService protocolService = gatt.getService(CY01_PROTOCOL_SERVICE);
                if (protocolService != null) {
                    BluetoothGattCharacteristic write =
                            protocolService.getCharacteristic(CY01_PROTOCOL_WRITE);
                    BluetoothGattCharacteristic notify =
                            protocolService.getCharacteristic(CY01_PROTOCOL_NOTIFY);
                    if (write != null && (write.getProperties()
                            & (BluetoothGattCharacteristic.PROPERTY_WRITE
                            | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) {
                        protocolWriteCharacteristic = write;
                    }
                    if (notify != null && (notify.getProperties()
                            & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                            | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                        protocolNotifyCharacteristic = notify;
                        BluetoothGattDescriptor cccd = notify.getDescriptor(CCCD);
                        if (cccd != null) {
                            descriptorQueue.add(cccd);
                        }
                    }
                }
            }
            if (protocolWriteCharacteristic == null || protocolNotifyCharacteristic == null
                    || descriptorQueue.isEmpty()) {
                appendLog("Exact CY01 protocol service/characteristics were not all present; query buttons remain disabled.");
                return;
            }
            if (wearProbeMode) {
                // Gate supplementary subscriptions on the exact, usable CY01 protocol pair.
                for (var entry : WearProbeAllowList.CHARACTERISTIC_SERVICES.entrySet()) {
                    BluetoothGattService service = gatt.getService(entry.getValue());
                    BluetoothGattCharacteristic characteristic = service == null ? null
                            : service.getCharacteristic(entry.getKey());
                    BluetoothGattDescriptor descriptor = characteristic == null ? null
                            : characteristic.getDescriptor(CCCD);
                    if (characteristic == null || descriptor == null
                            || (characteristic.getProperties() & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                            | BluetoothGattCharacteristic.PROPERTY_INDICATE)) == 0) {
                        protocolSubscriptionFailed = true;
                        recordNote("SUBSCRIPTION MISSING " + entry.getValue() + "/" + entry.getKey());
                    } else {
                        synchronized (descriptorQueue) { descriptorQueue.add(descriptor); }
                    }
                }
            }
            writeNextNotificationDescriptor(gatt);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (gatt != activeGatt) {
                return;
            }
            if (wearProbeMode && descriptor != pendingDescriptor) return;
            mainHandler.removeCallbacks(descriptorDeadline);
            pendingDescriptor = null;
            appendLog("CCCD " + descriptor.getCharacteristic().getUuid() + " write status=" + status);
            if (wearProbeMode) recordNote("SUBSCRIPTION RESULT " + descriptor.getCharacteristic().getService().getUuid()
                    + "/" + descriptor.getCharacteristic().getUuid() + " status=" + status);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                protocolSubscriptionFailed = true;
            }
            writeNextNotificationDescriptor(gatt);
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt,
                                          BluetoothGattCharacteristic characteristic,
                                          int status) {
            if (gatt != activeGatt || !CY01_PROTOCOL_WRITE.equals(characteristic.getUuid())) {
                return;
            }
            mainHandler.post(() -> finishCommandWrite(status));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt,
                                            BluetoothGattCharacteristic characteristic,
                                            byte[] value) {
            if (gatt == activeGatt) {
                logNotification(characteristic, value);
            }
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt,
                                            BluetoothGattCharacteristic characteristic) {
            if (gatt == activeGatt) {
                logNotification(characteristic, characteristic.getValue());
            }
        }
    };

    private void writeNextNotificationDescriptor(BluetoothGatt gatt) {
        if (gatt != activeGatt) {
            return;
        }
        BluetoothGattDescriptor descriptor;
        synchronized (descriptorQueue) {
            descriptor = descriptorQueue.poll();
        }
        if (descriptor == null) {
            boolean ready = !protocolSubscriptionFailed
                    && protocolWriteCharacteristic != null
                    && protocolNotifyCharacteristic != null;
            setProtocolReady(ready);
            if (wearProbeMode) {
                recordNote(ready ? "WEAR READY: all seven subscriptions acknowledged"
                        : "WEAR INCOMPLETE: at least one subscription failed or missing");
                return;
            }
            appendLog(ready
                    ? "CY01 protocol ready. Decoding notifications and enabling safe queries."
                    : "CY01 notification subscription failed; query buttons remain disabled.");

            return;
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            appendLog("Bluetooth permission disappeared before notification subscription.");
            protocolSubscriptionFailed = true;
            setProtocolReady(false);
            return;
        }
        BluetoothGattCharacteristic characteristic = descriptor.getCharacteristic();
        if (wearProbeMode && !CY01_PROTOCOL_NOTIFY.equals(characteristic.getUuid())
                && !WearProbeAllowList.allows(characteristic.getService().getUuid(), characteristic.getUuid())) {
            recordNote("SUBSCRIPTION rejected by allow-list");
            closeGatt();
            return;
        }
        boolean localEnabled = gatt.setCharacteristicNotification(characteristic, true);
        if (!localEnabled) {
            protocolSubscriptionFailed = true;
            if (wearProbeMode) recordNote("SUBSCRIPTION local enable failed " + characteristic.getUuid());
            mainHandler.post(() -> writeNextNotificationDescriptor(gatt));
            return;
        }
        byte[] value = (characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        int writeResult;
        pendingDescriptor = descriptor;
        if (wearProbeMode) mainHandler.postDelayed(descriptorDeadline, 5_000);
        if (wearProbeMode) recordNote("SUBSCRIPTION REQUEST " + characteristic.getService().getUuid()
                + "/" + characteristic.getUuid() + " CCCD=" + bytesToHex(value));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            writeResult = gatt.writeDescriptor(descriptor, value);
        } else {
            descriptor.setValue(value);
            writeResult = gatt.writeDescriptor(descriptor)
                    ? BluetoothGatt.GATT_SUCCESS : BluetoothGatt.GATT_FAILURE;
        }
        appendLog("Subscribing " + characteristic.getUuid() + ": local=" + localEnabled
                + ", request=" + writeResult);
        if (writeResult != BluetoothGatt.GATT_SUCCESS) {
            mainHandler.removeCallbacks(descriptorDeadline);
            pendingDescriptor = null;
            protocolSubscriptionFailed = true;
            if (wearProbeMode) recordNote("SUBSCRIPTION enqueue failed " + characteristic.getUuid() + " status=" + writeResult);
            mainHandler.post(() -> writeNextNotificationDescriptor(gatt));
        }
    }

    private void logNotification(BluetoothGattCharacteristic characteristic, byte[] value) {
        // Recorded raw and before decoding, so malformed and unrecognised frames
        // survive into the trace -- those are the ones worth having later.
        if (recorder != null) {
            if (wearProbeMode) recorder.notification(characteristic.getService().getUuid() + "/" + characteristic.getUuid(), value);
            else if (CY01_PROTOCOL_NOTIFY.equals(characteristic.getUuid())) recorder.notification(value);
        }
        if (wearProbeMode) {
            appendLog("PASSIVE NOTIFY " + characteristic.getUuid() + " len="
                    + (value == null ? 0 : value.length));
            return;
        }
        if (!CY01_PROTOCOL_NOTIFY.equals(characteristic.getUuid())) {
            appendLog("NOTIFY " + characteristic.getUuid() + " len="
                    + (value == null ? 0 : value.length) + " hex=" + bytesToHex(value));
            return;
        }
        for (Cy01FrameAssembler.Outcome outcome : frameAssembler.accept(value)) {
            byte[] packet = outcome.rawPacket();
            Cy01Frame frame = outcome.frame();
            if (frame != null && frame.command() == 0xFD) {
                handleThumbnailFragment(frame);
                continue;
            }
            for (String summary : trafficSummarizer.accept(packet)) {
                String raw = summary.startsWith("Malformed") || summary.startsWith("Unknown")
                        ? " raw=" + bytesToHex(packet) : "";
                appendLog("CY01 EVENT " + summary + raw);
            }
        }
    }

    private void replayGeneratedSamples() {
        RecordedSession fixture = RecordedSession.Companion.loadResource(
                "fixtures/probe-offline-replay-demo.ndjson", getClassLoader());
        List<byte[]> packets = new ArrayList<>();
        for (RecordedEntry.Notify entry : fixture.getNotifies()) {
            packets.add(entry.bytes());
        }

        appendLog("--- Offline replay of generated CY01 notifications ---");
        for (String summary : Cy01Replay.summarize(packets)) {
            appendLog("REPLAY " + summary);
        }
        appendLog("--- Offline replay complete; no Bluetooth device was used ---");
    }

    private void setProtocolReady(boolean ready) {
        protocolReady = ready;
        runOnUiThread(() -> {
            for (Button button : protocolCommandButtons) {
                button.setEnabled(ready);
            }
        });
    }

    private void resetProtocolState() {
        frameAssembler.reset();
        resetThumbnailState();
        for (String summary : trafficSummarizer.flush()) {
            appendLog("CY01 EVENT " + summary);
        }
        synchronized (descriptorQueue) {
            descriptorQueue.clear();
        }
        synchronized (commandQueue) {
            commandQueue.clear();
            activeCommand = null;
            commandGeneration++;
        }
        protocolWriteCharacteristic = null;
        protocolNotifyCharacteristic = null;
        protocolSubscriptionFailed = false;
        setProtocolReady(false);
    }

    private void enqueueSafeQuery(String name, byte[] packet) {
        if (wearProbeMode) {
            appendLog("The passive wear test blocks all protocol queries.");
            return;
        }
        if (!protocolReady || activeGatt == null || protocolWriteCharacteristic == null) {
            appendLog("Cannot query " + name + ": connect to the exact CY01 protocol service first.");
            return;
        }
        synchronized (commandQueue) {
            commandQueue.add(new PendingCommand(name, packet.clone()));
        }
        writeNextCommand();
    }

    @SuppressWarnings("deprecation")
    private void writeNextCommand() {
        BluetoothGatt gatt = activeGatt;
        BluetoothGattCharacteristic characteristic = protocolWriteCharacteristic;
        PendingCommand command;
        int generation;
        synchronized (commandQueue) {
            if (activeCommand != null || commandQueue.isEmpty()) {
                return;
            }
            if (!protocolReady || gatt == null || characteristic == null) {
                commandQueue.clear();
                return;
            }
            command = commandQueue.remove();
            activeCommand = command;
            generation = ++commandGeneration;
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            appendLog("Cannot query " + command.name() + ": Bluetooth permission is missing.");
            finishCommandWrite(BluetoothGatt.GATT_FAILURE);
            return;
        }

        int writeType = (characteristic.getProperties()
                & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        int writeResult;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            writeResult = gatt.writeCharacteristic(characteristic, command.packet().clone(), writeType);
        } else {
            characteristic.setWriteType(writeType);
            characteristic.setValue(command.packet().clone());
            writeResult = gatt.writeCharacteristic(characteristic)
                    ? BluetoothGatt.GATT_SUCCESS : BluetoothGatt.GATT_FAILURE;
        }
        appendLog("SAFE QUERY " + command.name() + " write request=" + writeResult
                + " packet=" + bytesToHex(command.packet()));
        if (recorder != null) {
            recorder.write(command.packet());
        }
        if (writeResult != BluetoothGatt.GATT_SUCCESS) {
            finishCommandWrite(writeResult);
            return;
        }
        mainHandler.postDelayed(() -> abortTimedOutCommand(generation), COMMAND_WRITE_TIMEOUT_MS);
    }

    private void finishCommandWrite(int status) {
        PendingCommand completed;
        synchronized (commandQueue) {
            completed = activeCommand;
            if (completed == null) {
                return;
            }
            activeCommand = null;
            commandGeneration++;
        }
        appendLog("SAFE QUERY " + completed.name() + " write status=" + status);
        writeNextCommand();
    }

    private void abortTimedOutCommand(int generation) {
        PendingCommand timedOut;
        synchronized (commandQueue) {
            if (activeCommand == null || commandGeneration != generation) {
                return;
            }
            timedOut = activeCommand;
            activeCommand = null;
            commandQueue.clear();
            commandGeneration++;
        }
        appendLog("SAFE QUERY " + timedOut.name()
                + " timed out; queued writes were aborted to preserve GATT ordering.");
    }

    private void dumpAudioRoutes() {
        if (audioManager == null) {
            appendLog("AudioManager is unavailable.");
            return;
        }
        appendLog("--- Android audio-device inventory ---");
        for (AudioDeviceInfo device : audioManager.getDevices(
                AudioManager.GET_DEVICES_INPUTS | AudioManager.GET_DEVICES_OUTPUTS)) {
            appendLog(formatAudioDevice(device));
        }
        appendLog("--- Available communication devices ---");
        for (AudioDeviceInfo device : audioManager.getAvailableCommunicationDevices()) {
            appendLog(formatAudioDevice(device));
        }
        AudioDeviceInfo selected = audioManager.getCommunicationDevice();
        appendLog("Selected communication device: " + (selected == null ? "none" : formatAudioDevice(selected)));
    }

    private void registerAudioRouteObserver() {
        if (audioManager == null) {
            return;
        }
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler);
    }

    private void playSpeakerTone() {
        appendLog("Playing a 500 ms media-stream tone. It should sound through the glasses when Audio is active.");
        ToneGenerator tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 55);
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 500);
        mainHandler.postDelayed(tone::release, 700);
    }

    private void monitorMicrophone() {
        if (!requirePermissions("Microphone monitor")) {
            return;
        }
        if (!microphoneRunning.compareAndSet(false, true)) {
            appendLog("A microphone monitor is already running.");
            return;
        }
        AudioDeviceInfo bluetoothInput = null;
        for (AudioDeviceInfo device : audioManager.getAvailableCommunicationDevices()) {
            if (device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || device.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                bluetoothInput = device;
                break;
            }
        }
        if (bluetoothInput == null) {
            appendLog("No Bluetooth communication device is available. Confirm the Calls switch is enabled.");
            microphoneRunning.set(false);
            return;
        }
        AudioDeviceInfo selectedDevice = bluetoothInput;
        audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        boolean selected = audioManager.setCommunicationDevice(selectedDevice);
        appendLog("Requested communication route " + formatAudioDevice(selectedDevice) + ": " + selected);
        appendLog("Speak near the glasses for five seconds. Audio is measured only and is not saved.");
        mainHandler.postDelayed(() -> new Thread(this::runMicrophoneMeasurement, "cy01-mic-probe").start(), 700);
    }

    private void runMicrophoneMeasurement() {
        final int sampleRate = 16_000;
        int minimum = AudioRecord.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufferSize = Math.max(minimum, 4096);
        AudioRecord recorder = null;
        try {
            recorder = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(bufferSize)
                    .build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                appendLog("AudioRecord did not initialise.");
                return;
            }
            recorder.startRecording();
            AudioDeviceInfo routed = recorder.getRoutedDevice();
            appendLog("Microphone recording route: " + (routed == null ? "unknown" : formatAudioDevice(routed)));
            short[] samples = new short[bufferSize / 2];
            long deadline = SystemClock.elapsedRealtime() + 5_000;
            long count = 0;
            double sumSquares = 0;
            int peak = 0;
            while (SystemClock.elapsedRealtime() < deadline) {
                int read = recorder.read(samples, 0, samples.length, AudioRecord.READ_BLOCKING);
                if (read <= 0) {
                    continue;
                }
                for (int i = 0; i < read; i++) {
                    int sample = samples[i];
                    int absolute = Math.abs(sample);
                    if (absolute > peak) {
                        peak = absolute;
                    }
                    sumSquares += (double) sample * sample;
                }
                count += read;
            }
            double rms = count == 0 ? 0 : Math.sqrt(sumSquares / count) / 32768.0;
            appendLog(String.format(Locale.US,
                    "Mic result: samples=%d, RMS=%.4f, peak=%.4f. No audio retained.",
                    count, rms, peak / 32768.0));
        } catch (SecurityException | IllegalStateException exception) {
            appendLog("Microphone monitor failed: " + exception.getClass().getSimpleName()
                    + ": " + exception.getMessage());
        } finally {
            if (recorder != null) {
                try {
                    recorder.stop();
                } catch (IllegalStateException ignored) {
                    // The recorder may not have entered RECORDSTATE_RECORDING.
                }
                recorder.release();
            }
            audioManager.clearCommunicationDevice();
            audioManager.setMode(AudioManager.MODE_NORMAL);
            microphoneRunning.set(false);
        }
    }

    private void createMediaSession() {
        mediaSession = new MediaSession(this, "CY01 Probe media-key logger");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            @SuppressWarnings("deprecation")
            public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                KeyEvent event = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ? mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class)
                        : mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                appendLog("MEDIA BUTTON " + (event == null ? "unknown" : KeyEvent.keyCodeToString(event.getKeyCode())
                        + " action=" + keyActionName(event.getAction())));
                return true;
            }

            @Override public void onPlay() { appendLog("MEDIA CALLBACK play"); }
            @Override public void onPause() { appendLog("MEDIA CALLBACK pause"); }
            @Override public void onSkipToNext() { appendLog("MEDIA CALLBACK next"); }
            @Override public void onSkipToPrevious() { appendLog("MEDIA CALLBACK previous"); }
            @Override public void onStop() { appendLog("MEDIA CALLBACK stop"); }
        });
    }

    private void armMediaKeyLogger() {
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP;
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .build());
        mediaSession.setActive(true);
        appendLog("Media-key logger armed. It temporarily presents itself as the active media session.");
    }

    private void disarmMediaKeyLogger() {
        mediaSession.setActive(false);
        appendLog("Media-key logger disarmed.");
    }

    /**
     * Accumulates a thumbnail across fragments and requests the next one.
     *
     * Response payload observed on this unit: {@code 01 | photoId LE16 |
     * fragmentIndex LE16 | jpeg bytes}. Completion is judged from the JPEG
     * itself ending in FFD9 rather than from a flag, because no flag in the
     * header has been confirmed to mean "last".
     */
    private void handleThumbnailFragment(Cy01Frame frame) {
        byte[] payload = frame.payload();
        if (payload.length < 5) {
            appendLog("THUMBNAIL fragment too short: " + bytesToHex(payload));
            return;
        }
        int photoId = (payload[1] & 0xff) | ((payload[2] & 0xff) << 8);
        int fragment = (payload[3] & 0xff) | ((payload[4] & 0xff) << 8);
        int jpegLength = payload.length - 5;

        if (thumbnailJpeg == null || photoId != thumbnailPhotoId) {
            thumbnailJpeg = new ByteArrayOutputStream();
            thumbnailPhotoId = photoId;
            thumbnailNextFragment = 0;
            thumbnailRequests = 0;
        }
        thumbnailJpeg.write(payload, 5, jpegLength);
        appendLog("THUMBNAIL photo=" + photoId + " fragment=" + fragment
                + " +" + jpegLength + "B total=" + thumbnailJpeg.size() + "B");

        byte[] soFar = thumbnailJpeg.toByteArray();
        boolean complete = soFar.length >= 4
                && (soFar[soFar.length - 2] & 0xff) == 0xFF
                && (soFar[soFar.length - 1] & 0xff) == 0xD9;
        if (complete) {
            saveThumbnail(soFar, photoId);
            resetThumbnailState();
            return;
        }

        // A zero-length fragment is the device saying it has nothing to send --
        // which is what it answers when no recognition photo is pending. Chasing
        // that is pointless and, before this guard, unbounded.
        if (jpegLength == 0) {
            appendLog("THUMBNAIL no data returned (photo=" + photoId
                    + "). Take a recognition photo first: double-press the rear button.");
            resetThumbnailState();
            return;
        }
        if (photoId == 0) {
            appendLog("THUMBNAIL device reported no pending photo; stopping.");
            resetThumbnailState();
            return;
        }
        if (++thumbnailRequests >= MAX_THUMBNAIL_FRAGMENTS) {
            appendLog("THUMBNAIL stopped after " + thumbnailRequests
                    + " requests without an end marker; kept " + soFar.length + "B.");
            resetThumbnailState();
            return;
        }

        thumbnailNextFragment = fragment + 1;
        enqueueSafeQuery("thumbnail-fragment-" + thumbnailNextFragment,
                Cy01CommandFactory.thumbnailFragmentQuery(thumbnailNextFragment));
    }

    private void resetThumbnailState() {
        thumbnailJpeg = null;
        thumbnailPhotoId = -1;
        thumbnailNextFragment = 0;
        thumbnailRequests = 0;
    }

    private void saveThumbnail(byte[] jpeg, int photoId) {
        try {
            File directory = new File(getExternalFilesDir(null), "thumbnails");
            if (!directory.isDirectory() && !directory.mkdirs()) {
                appendLog("THUMBNAIL could not create output directory.");
                return;
            }
            File target = new File(directory, "photo-" + photoId + ".jpg");
            java.nio.file.Files.write(target.toPath(), jpeg);
            appendLog("THUMBNAIL complete: " + jpeg.length + " bytes -> " + target.getAbsolutePath());
        } catch (Exception exception) {
            appendLog("THUMBNAIL save failed: " + exception.getMessage());
        }
    }

    private void recordNote(String text) {
        appendLog("NOTE " + text);
        if (recorder != null) {
            recorder.note(text);
        } else {
            appendLog("  (not recorded: no active session trace)");
        }
    }

    private void shareLog() {
        String snapshot;
        synchronized (logBuffer) {
            snapshot = logBuffer.toString();
        }

        Uri uri;
        try {
            File logDirectory = new File(getCacheDir(), "logs");
            if (!logDirectory.isDirectory() && !logDirectory.mkdirs()) {
                appendLog("Could not create the log export directory.");
                return;
            }
            File exported = new File(logDirectory,
                    "cy01-probe-" + System.currentTimeMillis() + ".log");
            Files.write(exported.toPath(), snapshot.getBytes(StandardCharsets.UTF_8));
            uri = FileProvider.getUriForFile(this, getPackageName() + ".logs", exported);
        } catch (IOException | IllegalArgumentException exception) {
            appendLog("Could not export the log: " + exception.getMessage());
            return;
        }

        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_SUBJECT, "CY01 Probe log");
        share.putExtra(Intent.EXTRA_STREAM, uri);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(share, "Share CY01 Probe log"));
    }

    private void clearLog() {
        logBuffer.setLength(0);
        runOnUiThread(() -> logView.setText(""));
    }

    private void appendLog(String message) {
        // Mirror to logcat so a session can be followed from the desktop with
        // `adb logcat -s CY01:V` instead of read off the phone screen. logcat
        // stamps its own time, so the bare message goes out rather than the
        // display line.
        Log.i(LOG_TAG, message);
        String timestamp;
        synchronized (clock) {
            timestamp = clock.format(new Date());
        }
        String line = timestamp + "  " + message + "\n";
        boolean trimmed = false;
        String snapshot = null;
        synchronized (logBuffer) {
            logBuffer.append(line);
            if (logBuffer.length() > MAX_LOG_CHARS) {
                int target = logBuffer.length() - MAX_LOG_CHARS;
                int newline = logBuffer.indexOf("\n", target);
                logBuffer.delete(0, newline >= 0 ? newline + 1 : target);
                trimmed = true;
                snapshot = logBuffer.toString();
            }
        }
        boolean replaceText = trimmed;
        String boundedSnapshot = snapshot;
        runOnUiThread(() -> {
            if (replaceText) {
                logView.setText(boundedSnapshot);
            } else {
                logView.append(line);
            }
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private String formatAudioDevice(AudioDeviceInfo device) {
        return "id=" + device.getId()
                + " type=" + audioTypeName(device.getType())
                + " product=\"" + device.getProductName() + "\""
                + " source=" + device.isSource()
                + " sink=" + device.isSink();
    }

    private static String audioTypeName(int type) {
        return switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO";
            case AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET";
            case AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE_SPEAKER";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET";
            default -> "TYPE_" + type;
        };
    }

    private static String profileStateName(int state) {
        return switch (state) {
            case BluetoothProfile.STATE_CONNECTED -> "CONNECTED";
            case BluetoothProfile.STATE_CONNECTING -> "CONNECTING";
            case BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED";
            case BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING";
            default -> "STATE_" + state;
        };
    }

    private static String keyActionName(int action) {
        return switch (action) {
            case KeyEvent.ACTION_DOWN -> "DOWN";
            case KeyEvent.ACTION_UP -> "UP";
            case KeyEvent.ACTION_MULTIPLE -> "MULTIPLE";
            default -> "ACTION_" + action;
        };
    }

    private static String propertiesToString(int properties) {
        List<String> names = new ArrayList<>();
        if ((properties & BluetoothGattCharacteristic.PROPERTY_READ) != 0) names.add("READ");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) names.add("WRITE");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) names.add("WRITE_NO_RESPONSE");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) names.add("NOTIFY");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) names.add("INDICATE");
        return names.isEmpty() ? "NONE" : String.join("|", names);
    }

    private static String bytesToHex(byte[] value) {
        if (value == null || value.length == 0) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        int maximum = Math.min(value.length, 128);
        for (int i = 0; i < maximum; i++) {
            builder.append(String.format(Locale.US, "%02X", value[i] & 0xff));
            if (i + 1 < maximum) builder.append(' ');
        }
        if (value.length > maximum) builder.append(" …");
        return builder.toString();
    }

    private void closeGatt() {
        if (wearProbeMode) getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mainHandler.removeCallbacks(descriptorDeadline);
        mainHandler.removeCallbacks(wearDeadline);
        pendingDescriptor = null;
        if (recorder != null) {
            if (wearProbeMode) recorder.gatt("localClose", null, null);
            recorder.close();
            recorder = null;
        }
        resetProtocolState();
        if (activeGatt == null) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            activeGatt.disconnect();
        }
        activeGatt.close();
        activeGatt = null;
    }

    @Override
    protected void onStop() {
        if (wearProbeMode) {
            recordNote("WEAR foreground lost; ending passive session");
            closeGatt();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopBleScan();
        closeGatt();
        if (mediaSession != null) {
            mediaSession.release();
        }
        if (audioManager != null) {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback);
            audioManager.clearCommunicationDevice();
            audioManager.setMode(AudioManager.MODE_NORMAL);
        }
        super.onDestroy();
    }
}
