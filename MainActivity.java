package com.example.dalicheck;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Tiny test: can this phone talk to the Tridonic DALI USB? */
public class MainActivity extends Activity {
    private static final int VENDOR = 0x17B5, PRODUCT = 0x0020;
    private static final String PERMISSION = "com.example.dalicheck.USB";

    private UsbManager usb;
    private UsbDeviceConnection link;
    private UsbInterface port;
    private UsbEndpoint in, out;
    private TextView log;
    private int ticket;
    private boolean busy;

    private final BroadcastReceiver answer = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect();
            else say("Permission was not given.");
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(40, 40, 40, 40);
        button(page, "1. Connect", this::connect);
        button(page, "2. Any driver there?", () -> send("ask", 0x91));
        button(page, "Off", () -> send("off", 0x00));
        button(page, "On", () -> send("on", 0x05));
        log = new TextView(this);
        log.setTextSize(16);
        page.addView(log);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        setContentView(scroll);

        IntentFilter filter = new IntentFilter(PERMISSION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(answer, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(answer, filter);
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(answer);
        close();
        super.onDestroy();
    }

    private void button(LinearLayout page, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        page.addView(b);
    }

    private void say(String text) {
        runOnUiThread(() -> log.append(text + "\n"));
    }

    private void close() {
        if (link != null) {
            link.releaseInterface(port);
            link.close();
            link = null;
        }
    }

    private void connect() {
        if (busy) return;
        try {
            close();
            UsbDevice found = null;
            say("USB devices the phone sees: " + usb.getDeviceList().size());
            for (UsbDevice d : usb.getDeviceList().values()) {
                say(String.format("  %04X:%04X %s", d.getVendorId(), d.getProductId(), d.getProductName()));
                if (d.getVendorId() == VENDOR && d.getProductId() == PRODUCT) found = d;
            }
            if (found == null) {
                say("DALI USB not found. Check the adapter and replug it.");
                return;
            }
            if (!usb.hasPermission(found)) {
                int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                Intent reply = new Intent(PERMISSION).setPackage(getPackageName());
                usb.requestPermission(found, PendingIntent.getBroadcast(this, 0, reply, flags));
                return;
            }
            open(found);
        } catch (Exception error) {
            say("Could not connect: " + error);
        }
    }

    private void open(UsbDevice device) {
        in = out = null;
        port = null;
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
        if (port == null || in == null) {
            say("This USB device does not look as expected.");
            return;
        }
        UsbDeviceConnection opened = usb.openDevice(device);
        if (opened == null || !opened.claimInterface(port, true)) {
            if (opened != null) opened.close();
            say("Android would not let the app open the DALI USB.");
            return;
        }
        link = opened;
        say("Connected: " + device.getProductName());
    }

    /** Sends one command to every driver (broadcast) and reports the reply. */
    private void send(String name, int command) {
        if (link == null) {
            say("Tap Connect first.");
            return;
        }
        if (busy) return;
        busy = true;
        ticket = ticket % 255 + 1;
        new Thread(() -> {
            String result;
            try {
                result = exchange(name, command, ticket);
            } catch (Exception error) {
                result = "failed: " + error;
            }
            say(name + ": " + result);
            runOnUiThread(() -> busy = false);
        }).start();
    }

    private String exchange(String name, int command, int number) {
        byte[] reply = new byte[64];
        // Throw away old messages that are still waiting.
        for (int i = 0; i < 20 && link.bulkTransfer(in, reply, reply.length, 10) > 0; i++) { }

        byte[] packet = new byte[64];
        packet[0] = 0x12;          // send this on the DALI wires
        packet[1] = (byte) number; // to match the reply to the question
        packet[3] = 0x03;          // a normal 16-bit DALI message
        packet[6] = (byte) 0xFF;   // everyone
        packet[7] = (byte) command;

        int sent = out != null
                ? link.bulkTransfer(out, packet, packet.length, 500)
                : link.controlTransfer(0x21, 0x09, 0x0200, port.getId(), packet, packet.length, 500);
        if (sent < 0) return "could not send to the interface";

        long end = SystemClock.elapsedRealtime() + 800;
        while (SystemClock.elapsedRealtime() < end) {
            if (link.bulkTransfer(in, reply, reply.length, 100) < 9) continue;
            if (reply[0] != 0x12 || (reply[8] & 0xFF) != number) continue;
            int type = reply[1] & 0xFF, value = reply[5] & 0xFF;
            boolean ask = name.equals("ask");
            if (type == 0x72) return ask ? "YES, a driver replied" : "Reply " + value;
            if (type == 0x71) return ask ? "NO driver replied. Check mains and DALI wires." : "Sent";
            if (type == 0x77 && value == 3) return "YES, several drivers replied together";
            if (type == 0x77 && value == 2) return "DALI wires are shorted or have no power";
        }
        return "the interface did not answer";
    }
}
