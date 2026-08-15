package com.oai.frameloopcaster;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

final class UpnpDiscovery {
    private static final String TAG = "FrameLoopDiscovery";

    private UpnpDiscovery() {}

    static List<UpnpRenderer> discover(Context context) throws Exception {
        WifiManager.MulticastLock multicastLock = null;
        WifiManager wifiManager = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wifiManager != null) {
            multicastLock = wifiManager.createMulticastLock("FrameLoopCaster:SSDP");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        }

        try {
            return discoverWithMulticastEnabled();
        } finally {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        }
    }

    private static List<UpnpRenderer> discoverWithMulticastEnabled() throws Exception {
        Set<String> locations = new LinkedHashSet<>();

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(700);
            Set<InetAddress> destinations = discoveryDestinations();
            String[] searchTargets = new String[] {
                    "urn:schemas-upnp-org:device:MediaRenderer:1",
                    // Several older Samsung generations only answer this broader search reliably.
                    "ssdp:all"
            };
            for (String target : searchTargets) {
                String request = "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\n" +
                        "ST: " + target + "\r\n\r\n";
                byte[] data = request.getBytes(StandardCharsets.UTF_8);
                for (InetAddress destination : destinations) {
                    DatagramPacket packet = new DatagramPacket(data, data.length,
                            destination, 1900);
                    socket.send(packet);
                    socket.send(packet);
                }
            }

            long deadline = System.currentTimeMillis() + 4200;
            while (System.currentTimeMillis() < deadline) {
                try {
                    byte[] buf = new byte[8192];
                    DatagramPacket response = new DatagramPacket(buf, buf.length);
                    socket.receive(response);
                    String text = new String(response.getData(), 0, response.getLength(), StandardCharsets.UTF_8);
                    String location = header(text, "location");
                    if (location != null) locations.add(location);
                } catch (java.net.SocketTimeoutException ignored) {
                    // Continue until the overall discovery deadline.
                }
            }
        }

        List<UpnpRenderer> renderers = new ArrayList<>();
        for (String location : locations) {
            try {
                renderers.add(UpnpRenderer.fromDescription(location));
            } catch (Exception ignored) {}
        }
        if (renderers.isEmpty()) renderers.addAll(discoverSamsungDmrFallback());
        return renderers;
    }

    private static List<UpnpRenderer> discoverSamsungDmrFallback() throws Exception {
        Inet4Address localAddress = findWifiIpv4();
        if (localAddress == null) {
            Log.w(TAG, "Samsung fallback skipped: no Wi-Fi IPv4 address");
            return Collections.emptyList();
        }

        byte[] addressBytes = localAddress.getAddress();
        String subnet = (addressBytes[0] & 0xff) + "." +
                (addressBytes[1] & 0xff) + "." +
                (addressBytes[2] & 0xff) + ".";
        int localHost = addressBytes[3] & 0xff;
        Log.i(TAG, "Samsung fallback scanning " + subnet + "0/24");

        List<Callable<UpnpRenderer>> tasks = new ArrayList<>();
        for (int host = 1; host <= 254; host++) {
            if (host == localHost) continue;
            final String hostAddress = subnet + host;
            tasks.add(() -> probeSamsungDmr(hostAddress));
        }

        ExecutorService probes = Executors.newFixedThreadPool(32);
        List<Future<UpnpRenderer>> futures;
        try {
            // One global limit keeps discovery responsive even when most LAN addresses are unused.
            futures = probes.invokeAll(tasks, 4, TimeUnit.SECONDS);
        } finally {
            probes.shutdownNow();
        }

        List<UpnpRenderer> found = new ArrayList<>();
        Set<String> controls = new LinkedHashSet<>();
        for (Future<UpnpRenderer> future : futures) {
            if (future.isCancelled()) continue;
            try {
                UpnpRenderer renderer = future.get();
                if (renderer != null && controls.add(renderer.avTransportControlUrl)) {
                    found.add(renderer);
                }
            } catch (Exception ignored) {}
        }
        Log.i(TAG, "Samsung fallback found " + found.size() + " renderer(s)");
        return found;
    }

    private static UpnpRenderer probeSamsungDmr(String hostAddress) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(hostAddress, 9197), 180);
        } catch (Exception ignored) {
            return null;
        }

        Log.i(TAG, "Samsung DMR port found at " + hostAddress);
        try {
            UpnpRenderer renderer = UpnpRenderer.fromDescription(
                    "http://" + hostAddress + ":9197/dmr");
            Log.i(TAG, "Samsung renderer parsed: " + renderer.friendlyName);
            return renderer;
        } catch (Exception e) {
            Log.w(TAG, "Port 9197 at " + hostAddress + " is not a usable DMR", e);
            return null;
        }
    }

    private static Inet4Address findWifiIpv4() throws Exception {
        for (NetworkInterface networkInterface :
                Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!networkInterface.isUp() || networkInterface.isLoopback()) continue;
            String name = networkInterface.getName() == null
                    ? "" : networkInterface.getName().toLowerCase(Locale.ROOT);
            if (!(name.startsWith("wlan") || name.startsWith("wifi"))) continue;
            for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                    return (Inet4Address) address;
                }
            }
        }
        return null;
    }

    private static Set<InetAddress> discoveryDestinations() throws Exception {
        Set<InetAddress> destinations = new LinkedHashSet<>();
        destinations.add(InetAddress.getByName("239.255.255.250"));

        // Directed broadcast is a useful fallback on Android Wi-Fi stacks that filter incoming
        // multicast. Older Samsung renderers commonly answer it even when multicast responses
        // never reach the app. Derive it from the active interface rather than assuming /24.
        for (NetworkInterface networkInterface :
                Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!networkInterface.isUp() || networkInterface.isLoopback()) continue;
            String name = networkInterface.getName() == null
                    ? "" : networkInterface.getName().toLowerCase(Locale.ROOT);
            if (!(name.startsWith("wlan") || name.startsWith("wifi"))) continue;
            for (InterfaceAddress interfaceAddress : networkInterface.getInterfaceAddresses()) {
                InetAddress broadcast = interfaceAddress.getBroadcast();
                if (broadcast != null) destinations.add(broadcast);
            }
        }
        return destinations;
    }

    private static String header(String response, String wanted) {
        for (String line : response.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (wanted.equals(key)) return line.substring(colon + 1).trim();
        }
        return null;
    }
}
