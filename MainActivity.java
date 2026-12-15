package com.example.dalicheck;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DALI driver tester, version 1.
 *
 * Every command goes to "everyone" (DALI calls this broadcast), so a new
 * driver needs no address. Connect one driver at a time.
 * It only reads and controls: no addresses, saved settings or driver current
 * are changed.
 */
public class MainActivity extends Activity {
    private static final int VENDOR = 0x17B5, PRODUCT = 0x0020; // Tridonic DALI USB
    private static final String PERMISSION = "com.example.dalicheck.USB";

    // First byte of a DALI message
    private static final int EVERYONE = 0xFF, EVERYONE_LEVEL = 0xFE;
    private static final int SET_DTR0 = 0xA3, SET_DTR1 = 0xC3, ENABLE_TYPE = 0xC1;
    // Second byte: commands and questions
    private static final int OFF = 0x00, MAXIMUM = 0x05;
    private static final int PRESENT = 0x91, LAMP_FAILURE = 0x92, DEVICE_TYPE = 0x99;
    private static final int NEXT_TYPE = 0xA7, ACTUAL_LEVEL = 0xA0, MAX_LEVEL = 0xA1;
    private static final int MIN_LEVEL = 0xA2, READ_DTR0 = 0x98;
    // Colour (DT8) commands
    private static final int SET_TC = 0xE7, ACTIVATE = 0xE2, QUERY_COLOUR = 0xFA;
    private static final int TC_NOW = 2, TC_COOLEST = 128, TC_WARMEST = 130;

    private static final int NO_REPLY = -1, COLLISION = -2, WAITING = -3;
    private static final int GREEN = 0xFF2E9E44, RED = 0xFFD93025, GRAY = 0xFF888888;

    /** The interface was unplugged. */
    private static class Gone extends IOException {
        Gone() { super("DALI USB disconnected"); }
    }

    /** Facts that do not change while one driver stays connected. */
    private static class Facts {
        int min = -1, max = -1, warm = 0, cool = 0;
        boolean colourDriver;
    }

    private static class Step {
        final String text;
        final boolean ok, info;
        Step(boolean ok, String text, boolean info) {
            this.ok = ok;
            this.text = text;
            this.info = info;
        }
    }

    private interface Job { void run() throws IOException; }

    // All USB work happens on this one thread, one command at a time.
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor();
    private UsbManager usb;
    private UsbDeviceConnection link;
    private UsbInterface port;
    private UsbEndpoint in, out;
    private Facts facts;
    private int ticket;
    private boolean asked, driverWasThere;
    private volatile boolean visible, testing, closing;
    private volatile boolean whole, wholeKnown, wholeTunable; // whole-light mode
    private volatile int expected = 2;                        // drivers the operator expects

    private final AtomicInteger newLevel = new AtomicInteger(-1);
    private final AtomicInteger newKelvin = new AtomicInteger(-1);

    private TextView status, detail, verdict, level, colourLabel;
    private Button connectButton, testButton, onButton, offButton, modeButton;
    private Button minusButton, plusButton;
    private TextView countText, question;
    private LinearLayout countRow, answerRow;
    private List<Step> waiting; // steps of a whole-light test waiting for the operator's answer
    private SeekBar dim, colour;
    private LinearLayout results, colourBox;
    private int warmest;
    private boolean dragging;

    private final BroadcastReceiver usbNews = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (PERMISSION.equals(intent.getAction())) {
                if (!intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    showStatus("Permission not given", "Tap Connect to ask again.", RED);
                }
            } else {
                io.execute(() -> {
                    asked = false;
                    UsbDevice still = find();
                    if (still == null) disconnect();
                });
            }
        }
    };

    // ---------------------------------------------------------------- screen

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(48, 48, 48, 48);

        text(page, 14).setText("DALI tester, version 1.2");
        status = text(page, 24);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        detail = text(page, 16);
        connectButton = button(page, "Connect", () -> io.execute(() -> asked = false));

        modeButton = button(page, "Mode: one driver (tap to change)", this::changeMode);
        countRow = new LinearLayout(this);
        countRow.setOrientation(LinearLayout.HORIZONTAL);
        minusButton = button(countRow, "\u2212", () -> setCount(expected - 1));
        countText = text(countRow, 18);
        countText.setPadding(32, 8, 32, 8);
        plusButton = button(countRow, "+", () -> setCount(expected + 1));
        countRow.setVisibility(View.GONE);
        page.addView(countRow);
        setCount(expected);

        testButton = button(page, "TEST DRIVER", () -> {
            if (whole) startWholeTest();
            else startTest();
        });
        testButton.setTextSize(22);
        testButton.setPadding(0, 48, 0, 48);

        verdict = text(page, 40);
        verdict.setTypeface(Typeface.DEFAULT_BOLD);
        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        page.addView(results);

        answerRow = new LinearLayout(this);
        answerRow.setOrientation(LinearLayout.VERTICAL);
        question = text(answerRow, 18);
        button(answerRow, "Yes, all sections looked right", () -> answer(true));
        button(answerRow, "No, something looked wrong", () -> answer(false));
        answerRow.setVisibility(View.GONE);
        page.addView(answerRow);

        onButton = button(page, "On", () -> submit(() -> exchange(EVERYONE, MAXIMUM)));
        offButton = button(page, "Off", () -> submit(() -> exchange(EVERYONE, OFF)));

        level = text(page, 16);
        level.setText("Brightness");
        dim = slider(page, 100);
        dim.setOnSeekBarChangeListener(new Drag() {
            @Override
            public void moved(int percent) {
                level.setText("Brightness " + percent + " %");
                latest(newLevel, percent, value -> exchange(EVERYONE_LEVEL, arcFor(value)));
            }
        });

        colourBox = new LinearLayout(this);
        colourBox.setOrientation(LinearLayout.VERTICAL);
        colourLabel = text(colourBox, 16);
        colour = slider(colourBox, 1);
        colour.setOnSeekBarChangeListener(new Drag() {
            @Override
            public void moved(int above) {
                int kelvin = warmest + above;
                colourLabel.setText("Colour " + kelvin + " K");
                latest(newKelvin, kelvin, MainActivity.this::setKelvin);
            }
        });
        colourBox.setVisibility(View.GONE);
        page.addView(colourBox);

        text(page, 14).setText("Whole-light mode: the app cannot count the drivers or notice a missing one. "
                + "You check by eye that every section lights.");
        text(page, 14).setText("Switch off the mains before changing the driver or LED board.");

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        setContentView(scroll);
        showStatus("Looking for the DALI USB...", "", 0);
        controls(false);

        IntentFilter filter = new IntentFilter(PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbNews, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbNews, filter);

        io.scheduleWithFixedDelay(this::tick, 0, 1500, TimeUnit.MILLISECONDS);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onStop() {
        visible = false;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        closing = true;
        unregisterReceiver(usbNews);
        io.execute(this::disconnect);
        io.shutdown();
        super.onDestroy();
    }

    private TextView text(LinearLayout parent, int size) {
        TextView view = new TextView(this);
        view.setTextSize(size);
        view.setPadding(0, 8, 0, 8);
        parent.addView(view);
        return view;
    }

    private Button button(LinearLayout parent, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        parent.addView(b);
        return b;
    }

    private SeekBar slider(LinearLayout parent, int max) {
        SeekBar bar = new SeekBar(this);
        bar.setMax(max);
        bar.setPadding(32, 32, 32, 32);
        parent.addView(bar);
        return bar;
    }

    private abstract class Drag implements SeekBar.OnSeekBarChangeListener {
        abstract void moved(int value);
        @Override
        public void onProgressChanged(SeekBar bar, int value, boolean byFinger) {
            if (byFinger) moved(value);
        }
        @Override
        public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
        @Override
        public void onStopTrackingTouch(SeekBar bar) { dragging = false; }
    }

    private void showStatus(String title, String more, int tint) {
        runOnUiThread(() -> {
            status.setText(title);
            status.setTextColor(tint == 0 ? detail.getCurrentTextColor() : tint);
            detail.setText(more);
        });
    }

    private void controls(boolean ready) {
        runOnUiThread(() -> {
            boolean on = ready && !testing;
            testButton.setEnabled(on);
            onButton.setEnabled(on);
            offButton.setEnabled(on);
            dim.setEnabled(on);
            colour.setEnabled(on);
            connectButton.setVisibility(ready ? View.GONE : View.VISIBLE);
        });
    }

    private void clearResult() {
        runOnUiThread(() -> {
            verdict.setText("");
            results.removeAllViews();
            answerRow.setVisibility(View.GONE);
            waiting = null;
        });
    }

    // ------------------------------------------------------------- USB link

    private UsbDevice find() {
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (d.getVendorId() == VENDOR && d.getProductId() == PRODUCT) return d;
        }
        return null;
    }

    private void connect() throws IOException {
        UsbDevice device = find();
        if (device == null) {
            showStatus("No DALI USB", "Plug it into the adapter.", RED);
            return;
        }
        if (!usb.hasPermission(device)) {
            if (!asked) {
                asked = true;
                int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                Intent reply = new Intent(PERMISSION).setPackage(getPackageName());
                usb.requestPermission(device, PendingIntent.getBroadcast(this, 0, reply, flags));
                showStatus("Allow the DALI USB", "Tap OK or Allow in the pop-up.", 0);
            }
            return;
        }
        port = null;
        in = out = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface candidate = device.getInterface(i);
            if (candidate.getInterfaceClass() != UsbConstants.USB_CLASS_HID) continue;
            port = candidate;
            for (int e = 0; e < candidate.getEndpointCount(); e++) {
                UsbEndpoint end = candidate.getEndpoint(e);
                if (end.getDirection() == UsbConstants.USB_DIR_IN) in = end;
                else out = end;
            }
            break;
        }
        if (port == null || in == null) throw new IOException("Unexpected USB device");
        UsbDeviceConnection opened = usb.openDevice(device);
        if (opened == null || !opened.claimInterface(port, true)) {
            if (opened != null) opened.close();
            throw new IOException("Android would not open the DALI USB");
        }
        link = opened;
    }

    private void disconnect() {
        if (link != null) {
            link.releaseInterface(port);
            link.close();
            link = null;
        }
        facts = null;
        wholeKnown = false;
        if (!closing) {
            showStatus("No DALI USB", "Plug it into the adapter.", RED);
            controls(false);
        }
    }

    private void problem(Exception error) {
        if (error instanceof Gone) {
            asked = false;
            disconnect();
        } else {
            showStatus("Problem", String.valueOf(error.getMessage()), RED);
        }
    }

    /** Run one job on the USB thread, if the interface is connected. */
    private void submit(Job job) {
        io.execute(() -> {
            if (link == null) return;
            try {
                job.run();
            } catch (IOException | RuntimeException error) {
                problem(error);
            }
        });
    }

    private interface Value { void use(int value) throws IOException; }

    /** While a slider moves, send only its newest position. */
    private void latest(AtomicInteger box, int value, Value action) {
        if (box.getAndSet(value) != -1) return; // a send is already waiting
        submit(() -> {
            int newest = box.getAndSet(-1);
            if (newest >= 0) action.use(newest);
        });
    }

    // ---------------------------------------------------------- DALI basics

    /** Send one 16-bit DALI message and wait for what comes back. */
    private int exchange(int address, int data, boolean twice) throws IOException {
        if (link == null) throw new Gone();
        byte[] reply = new byte[64];
        for (int i = 0; i < 20 && link.bulkTransfer(in, reply, reply.length, 5) > 0; i++) { }

        ticket = ticket % 255 + 1;
        byte[] packet = new byte[64];
        packet[0] = 0x12;
        packet[1] = (byte) ticket;
        packet[2] = (byte) (twice ? 0x20 : 0);
        packet[3] = 0x03;
        packet[6] = (byte) address;
        packet[7] = (byte) data;
        int sent = out != null
                ? link.bulkTransfer(out, packet, packet.length, 500)
                : link.controlTransfer(0x21, 0x09, 0x0200, port.getId(), packet, packet.length, 500);
        if (sent < 0) throw new Gone();

        int echoes = twice ? 2 : 1, answer = WAITING;
        long end = SystemClock.elapsedRealtime() + 600;
        while (echoes > 0 || answer == WAITING) {
            if (SystemClock.elapsedRealtime() > end) {
                if (find() == null) throw new Gone();
                throw new IOException("The DALI USB did not answer in time");
            }
            if (link.bulkTransfer(in, reply, reply.length, 50) < 9) continue;
            if (reply[0] != 0x12 || (reply[8] & 0xFF) != ticket) continue;
            int type = reply[1] & 0xFF, value = reply[5] & 0xFF;
            if (type == 0x73) echoes--;                 // our message went out
            else if (type == 0x72) answer = value;      // a driver answered
            else if (type == 0x71) answer = NO_REPLY;
            else if (type == 0x77 && value == 3) answer = COLLISION;
            else if (type == 0x77 && value == 2) {
                throw new IOException("DALI wires are shorted or have no power");
            }
        }
        return answer;
    }

    private int exchange(int address, int data) throws IOException {
        return exchange(address, data, false);
    }

    /** A number from the driver, or -1 if it did not give a clear one. */
    private int ask(int question) throws IOException {
        int answer = exchange(EVERYONE, question);
        return answer >= 0 ? answer : NO_REPLY;
    }

    private boolean yes(int question) throws IOException {
        return exchange(EVERYONE, question) != NO_REPLY;
    }

    private int colourCommand(int command) throws IOException {
        exchange(ENABLE_TYPE, 8); // unlocks colour commands for the next message
        return exchange(EVERYONE, command);
    }

    /** A colour temperature in kelvin, or 0 if it could not be read. */
    private int readKelvin(int which) throws IOException {
        ask(ACTUAL_LEVEL);
        exchange(SET_DTR0, which);
        int high = colourCommand(QUERY_COLOUR);
        int low = ask(READ_DTR0);
        if (high < 0 || high == 255 || low < 0) return 0;
        int mirek = high * 256 + low;
        return mirek > 0 ? Math.round(1_000_000f / mirek) : 0;
    }

    /** Warmest and coolest colour temperature we may send, or 0 if none. */
    private int[] tuning() {
        if (whole) return wholeTunable ? new int[] {2700, 6500} : new int[] {0, 0};
        return facts != null ? new int[] {facts.warm, facts.cool} : new int[] {0, 0};
    }

    private void setKelvin(int kelvin) throws IOException {
        int[] range = tuning();
        if (range[0] == 0) return;
        int wanted = Math.max(range[0], Math.min(range[1], kelvin));
        int mirek = Math.round(1_000_000f / wanted);
        exchange(SET_DTR0, mirek & 0xFF);
        exchange(SET_DTR1, mirek >> 8);
        colourCommand(SET_TC);
        colourCommand(ACTIVATE);
    }

    /** True if the drivers all say they are colour-temperature (DT8) drivers. */
    private boolean isTunable() throws IOException {
        int first = ask(DEVICE_TYPE);
        if (first == 8) return true;
        // Drivers of different kinds (for example DT6 and DT8) answer differently,
        // so their replies collide. That means a mixed light: show the colour slider.
        // Drivers that cannot do colour simply ignore the colour commands.
        if (whole && first == COLLISION) return true;
        if (first == 255) {
            for (int i = 0; i < 16; i++) {
                int next = ask(NEXT_TYPE);
                if (whole && next == COLLISION) return true;
                if (next < 0 || next == 254) break;
                if (next == 8) return true;
            }
        }
        return false;
    }

    private Facts readFacts() throws IOException {
        Facts f = new Facts();
        int first = ask(DEVICE_TYPE);
        if (first == 8) f.colourDriver = true;
        if (first == 255) { // more than one type: ask for each
            for (int i = 0; i < 16; i++) {
                int next = ask(NEXT_TYPE);
                if (next < 0 || next == 254) break;
                if (next == 8) f.colourDriver = true;
            }
        }
        if (f.colourDriver) {
            int warm = readKelvin(TC_WARMEST);
            int cool = readKelvin(TC_COOLEST);
            if (warm > 0 && cool > warm) {
                f.warm = warm;
                f.cool = cool;
            }
        }
        f.min = ask(MIN_LEVEL);
        f.max = ask(MAX_LEVEL);
        return f;
    }

    private static int arcFor(int percent) {
        if (percent <= 0) return 0;
        long arc = Math.round((Math.log10(percent) + 1) * 253 / 3.0 + 1);
        return (int) Math.max(1, Math.min(254, arc));
    }

    private static int percentFor(int arc) {
        if (arc <= 0) return 0;
        return (int) Math.round(Math.pow(10, (arc - 1) / (253 / 3.0) - 1));
    }

    // ---------------------------------------------------------- live status

    private void tick() {
        if (!visible || closing) return;
        try {
            if (link == null) {
                connect();
                if (link == null) return;
            }
            if (!yes(PRESENT)) {
                facts = null;
                wholeKnown = false;
                driverWasThere = false;
                showStatus("No driver detected", "Check its mains supply and the two DALI wires.", RED);
                showDriver(null, NO_REPLY, 0, false);
            } else {
                if (!driverWasThere) {
                    clearResult(); // a new driver: forget the old result
                    wholeKnown = false;
                }
                driverWasThere = true;
                Facts shown;
                if (whole) {
                    if (!wholeKnown) {
                        wholeTunable = isTunable();
                        wholeKnown = true;
                    }
                    shown = new Facts(); // several drivers: no single set of facts
                    shown.warm = wholeTunable ? 2700 : 0;
                    shown.cool = wholeTunable ? 6500 : 0;
                } else {
                    if (facts == null || facts.min < 0) facts = readFacts();
                    shown = facts;
                }
                int arc = ask(ACTUAL_LEVEL);
                if (arc == 255) arc = NO_REPLY;
                int kelvin = shown.warm > 0 ? readKelvin(TC_NOW) : 0;
                showDriver(shown, arc, kelvin, yes(LAMP_FAILURE));
            }
            controls(true);
        } catch (IOException | RuntimeException error) {
            problem(error);
        }
    }

    private void showDriver(Facts f, int arc, int kelvin, boolean lampFailure) {
        if (f != null) {
            String unclear = whole ? "The drivers are at different levels."
                    : "Level unclear. Connect only one driver.";
            String more = arc < 0 ? unclear
                    : arc == 0 ? "Off"
                    : "Level " + arc + (f.min >= 0 ? ", lowest it can do " + f.min : "");
            if (lampFailure) showStatus("Lamp failure", "Check the LED board. " + more, RED);
            else showStatus(whole ? "Light connected" : "Driver connected", more, GREEN);
        }
        runOnUiThread(() -> {
            if (!dragging && f != null && arc >= 0) {
                if (arcFor(dim.getProgress()) != arc) dim.setProgress(percentFor(arc));
                level.setText("Brightness " + dim.getProgress() + " %");
            }
            if (f == null || f.warm == 0) {
                colourBox.setVisibility(View.GONE);
                return;
            }
            colourBox.setVisibility(View.VISIBLE);
            warmest = f.warm;
            colour.setMax(f.cool - f.warm);
            if (!dragging && kelvin > 0) {
                colour.setProgress(kelvin - f.warm);
                colourLabel.setText("Colour " + kelvin + " K");
            }
        });
    }

    // ----------------------------------------------------------------- test

    private void startTest() {
        if (testing) return;
        testing = true;
        controls(true);
        clearResult();
        verdict.post(() -> {
            verdict.setTextColor(status.getCurrentTextColor());
            verdict.setText("Testing...");
        });
        io.execute(() -> {
            List<Step> steps = new ArrayList<>();
            try {
                runTest(steps);
            } catch (IOException | RuntimeException error) {
                steps.add(new Step(false, "Test stopped: " + error.getMessage(), false));
                problem(error);
            }
            testing = false;
            if (!closing) {
                showResult(steps);
                controls(link != null);
            }
        });
    }

    private void note(List<Step> steps, boolean ok, String text) {
        add(steps, new Step(ok, text, false));
    }

    private void info(List<Step> steps, String text) {
        add(steps, new Step(true, text, true));
    }

    private void add(List<Step> steps, Step step) {
        steps.add(step);
        runOnUiThread(() -> line(step));
    }

    private void line(Step s) {
        TextView row = text(results, 18);
        row.setText((s.info ? "\u2022  " : s.ok ? "\u2713  " : "\u2717  ") + s.text);
        row.setTextColor(s.info ? GRAY : s.ok ? GREEN : RED);
    }

    private void showResult(List<Step> steps) {
        boolean passed = !steps.isEmpty();
        for (Step s : steps) passed &= s.ok;
        boolean result = passed;
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        runOnUiThread(() -> {
            results.removeAllViews();
            verdict.setText(result ? "PASS" : "FAIL");
            verdict.setTextColor(result ? GREEN : RED);
            for (Step s : steps) line(s);
            text(results, 14).setText("Tested at " + time);
        });
    }

    /** Step the driver through its levels and read back what it did. */
    private void runTest(List<Step> steps) throws IOException {
        if (!yes(PRESENT)) {
            driverWasThere = false;
            note(steps, false, "No reply. Check mains and the two DALI wires.");
            return;
        }
        driverWasThere = true;
        note(steps, true, "Driver replies");
        facts = readFacts();
        Facts f = facts;
        if (f.min < 0 || f.max < 0) {
            note(steps, false, "No clear answer. Connect only one driver at a time.");
            return;
        }
        int oldKelvin = f.warm > 0 ? readKelvin(TC_NOW) : 0;

        exchange(EVERYONE, MAXIMUM);
        check(steps, "Full", f.max);
        boolean failed = yes(LAMP_FAILURE);
        note(steps, !failed, failed ? "LED load: driver reports lamp failure" : "LED load: no fault reported");

        int half = arcFor(50);
        exchange(EVERYONE_LEVEL, half);
        check(steps, "50 %", Math.max(f.min, Math.min(f.max, half)));
        exchange(EVERYONE_LEVEL, 1);
        check(steps, "Lowest", f.min);

        if (f.colourDriver && f.warm == 0) {
            note(steps, false, "Colour driver, but its range could not be read. Not tested.");
        }
        if (f.warm > 0) {
            checkColour(steps, "Warm white", f.warm);
            checkColour(steps, "Cool white", f.cool);
            if (oldKelvin > 0) setKelvin(oldKelvin); // put the colour back
        }

        exchange(EVERYONE, OFF);
        check(steps, "Off", 0);
    }

    private void pause(int millis) throws IOException {
        SystemClock.sleep(millis); // time for the operator to watch the light
        if (closing) throw new IOException("App closed");
    }

    private void check(List<Step> steps, String name, int expected) throws IOException {
        pause(1500);
        int got = ask(ACTUAL_LEVEL);
        note(steps, got == expected, name + ": asked " + expected + ", driver says "
                + (got < 0 ? "nothing clear" : String.valueOf(got)));
    }

    private void checkColour(List<Step> steps, String name, int kelvin) throws IOException {
        exchange(EVERYONE_LEVEL, 254);
        setKelvin(kelvin);
        pause(1500);
        int got = readKelvin(TC_NOW);
        note(steps, got > 0 && Math.abs(got - kelvin) <= 150,
                name + ": asked " + kelvin + " K, driver says " + (got > 0 ? got + " K" : "nothing clear"));
    }

    // ---------------------------------------------------------- whole light

    private void changeMode() {
        if (testing) return;
        whole = !whole;
        modeButton.setText(whole ? "Mode: whole light (tap to change)" : "Mode: one driver (tap to change)");
        testButton.setText(whole ? "TEST WHOLE LIGHT" : "TEST DRIVER");
        countRow.setVisibility(whole ? View.VISIBLE : View.GONE);
        clearResult();
        io.execute(() -> {
            facts = null;
            wholeKnown = false;
        });
    }

    private void setCount(int count) {
        expected = Math.max(1, Math.min(20, count));
        countText.setText("Drivers in this light: " + expected);
    }

    private void startWholeTest() {
        if (testing) return;
        testing = true;
        controls(true);
        clearResult();
        verdict.post(() -> {
            verdict.setTextColor(status.getCurrentTextColor());
            verdict.setText("Testing...");
        });
        io.execute(() -> {
            List<Step> steps = new ArrayList<>();
            boolean needsAnswer = false;
            try {
                needsAnswer = runWhole(steps);
            } catch (IOException | RuntimeException error) {
                steps.add(new Step(false, "Test stopped: " + error.getMessage(), false));
                problem(error);
            }
            testing = false;
            if (closing) return;
            if (needsAnswer) askOperator(steps);
            else showResult(steps);
            controls(link != null);
        });
    }

    /** Runs the guided sequence. True if the operator's answer is still needed. */
    private boolean runWhole(List<Step> steps) throws IOException {
        int count = expected;
        if (!yes(PRESENT)) {
            driverWasThere = false;
            note(steps, false, "No reply. Check mains and the two DALI wires.");
            return false;
        }
        driverWasThere = true;
        note(steps, true, "Drivers reply");
        info(steps, "Expected " + count + " drivers (counted by eye, not by the app)");
        boolean tunable = isTunable();
        wholeTunable = tunable;
        wholeKnown = true;
        int oldKelvin = tunable ? readKelvin(TC_NOW) : 0;
        if (!tunable) info(steps, "No colour test: the drivers are not tunable white, or they differ");

        exchange(EVERYONE, MAXIMUM);
        look(steps, "Full", count);
        boolean failed = yes(LAMP_FAILURE);
        note(steps, !failed, failed ? "LED load: a driver reports lamp failure" : "LED load: no fault reported");
        exchange(EVERYONE_LEVEL, arcFor(50));
        look(steps, "50 %", count);
        exchange(EVERYONE_LEVEL, 1);
        look(steps, "Lowest", count);
        if (tunable) {
            exchange(EVERYONE_LEVEL, 254);
            setKelvin(2700);
            look(steps, "Warm white", count);
            setKelvin(6500);
            look(steps, "Cool white", count);
            if (oldKelvin > 0) setKelvin(oldKelvin); // put the colour back
        }
        exchange(EVERYONE, OFF);
        look(steps, "Off", count);

        for (Step s : steps) {
            if (!s.ok) return false;
        }
        return true;
    }

    /** Hold one stage so the operator can look, then note what the drivers report. */
    private void look(List<Step> steps, String name, int count) throws IOException {
        showStatus("Testing the whole light", "Look now: " + name + ". Do all " + count
                + " sections look the same?", 0);
        runOnUiThread(() -> {
            verdict.setTextColor(status.getCurrentTextColor());
            verdict.setText("Look: " + name);
        });
        pause(4000);
        if (!yes(PRESENT)) throw new IOException("The drivers stopped replying");
        int got = ask(ACTUAL_LEVEL);
        if (got == 255) got = NO_REPLY;
        info(steps, got >= 0 ? name + ": all drivers report level " + got
                : name + ": drivers report different levels (normal if driver types differ)");
    }

    private void askOperator(List<Step> steps) {
        int count = expected;
        runOnUiThread(() -> {
            waiting = steps;
            verdict.setTextColor(status.getCurrentTextColor());
            verdict.setText("Check by eye");
            question.setText("Did all " + count + " sections light and change evenly at every step?");
            answerRow.setVisibility(View.VISIBLE);
        });
        showStatus("Light connected", "Waiting for your answer.", 0);
    }

    private void answer(boolean ok) {
        List<Step> steps = waiting;
        if (steps == null) return;
        waiting = null;
        answerRow.setVisibility(View.GONE);
        steps.add(new Step(ok, ok ? "Operator: all " + expected + " sections looked right"
                : "Operator: something looked wrong", false));
        showResult(steps);
    }
}
