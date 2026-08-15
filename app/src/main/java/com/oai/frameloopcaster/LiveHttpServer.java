package com.oai.frameloopcaster;

import android.util.Log;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

final class LiveHttpServer implements AutoCloseable {
    private static final String TAG = "FrameLoopHttp";

    private final String pipePath;
    private final ServerSocket serverSocket;
    private final ExecutorService acceptor = Executors.newSingleThreadExecutor();
    private final ExecutorService clients = Executors.newCachedThreadPool();
    private final ExecutorService broadcaster = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<StreamClient> streamClients =
            new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    LiveHttpServer(String pipePath) throws Exception {
        this.pipePath = pipePath;
        this.serverSocket = new ServerSocket(0);
        this.serverSocket.setReuseAddress(true);
    }

    int getPort() { return serverSocket.getLocalPort(); }

    void start() {
        broadcaster.submit(this::broadcastPipe);
        acceptor.submit(() -> {
            while (!closed.get()) {
                try {
                    Socket socket = serverSocket.accept();
                    clients.submit(() -> handle(socket));
                } catch (Exception e) {
                    if (!closed.get()) e.printStackTrace();
                }
            }
        });
    }

    private void handle(Socket socket) {
        boolean handedToBroadcaster = false;
        try {
            socket.setTcpNoDelay(true);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String first = reader.readLine();
            if (first == null) return;
            boolean head = first.startsWith("HEAD ");
            StringBuilder requestSummary = new StringBuilder(first);
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                String lower = line.toLowerCase(java.util.Locale.ROOT);
                if (lower.startsWith("user-agent:") || lower.startsWith("range:") ||
                        lower.startsWith("transfermode.dlna.org:") ||
                        lower.startsWith("getcontentfeatures.dlna.org:") ||
                        lower.startsWith("timeseekrange.dlna.org:")) {
                    requestSummary.append(" | ").append(line);
                }
            }
            Log.i(TAG, socket.getInetAddress().getHostAddress() + " " + requestSummary);

            OutputStream out = socket.getOutputStream();
            String headers = "HTTP/1.0 200 OK\r\n" +
                    "Content-Type: video/mpeg\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Pragma: no-cache\r\n" +
                    "EXT:\r\n" +
                    "Accept-Ranges: none\r\n" +
                    "transferMode.dlna.org: Streaming\r\n" +
                    "contentFeatures.dlna.org: " + UpnpRenderer.DLNA_CONTENT_FEATURES +
                    "\r\n" +
                    "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            if (head) {
                Log.i(TAG, "HEAD response completed");
                return;
            }

            StreamClient client = new StreamClient(socket, out);
            streamClients.add(client);
            handedToBroadcaster = true;
            Log.i(TAG, "Streaming client joined; active=" + streamClients.size());
        } catch (Exception e) {
            // TV disconnect or Stop: expected for a live connection.
            Log.i(TAG, "HTTP client disconnected: " + e.getClass().getSimpleName() +
                    " (" + e.getMessage() + ")");
        } finally {
            if (!handedToBroadcaster) closeSocket(socket);
        }
    }

    private void broadcastPipe() {
        try (FileInputStream pipe = new FileInputStream(pipePath)) {
            Log.i(TAG, "FFmpeg pipe connected to persistent broadcaster");
            byte[] buffer = new byte[64 * 1024];
            int n;
            while (!closed.get() && (n = pipe.read(buffer)) >= 0) {
                for (StreamClient client : streamClients) {
                    try {
                        client.out.write(buffer, 0, n);
                        client.out.flush();
                        client.bytesSent += n;
                    } catch (Exception e) {
                        removeClient(client, e);
                    }
                }
            }
            Log.i(TAG, "FFmpeg pipe broadcaster ended");
        } catch (Exception e) {
            if (!closed.get()) {
                Log.e(TAG, "FFmpeg pipe broadcaster failed", e);
            }
        }
    }

    private void removeClient(StreamClient client, Exception cause) {
        if (!streamClients.remove(client)) return;
        closeSocket(client.socket);
        Log.i(TAG, "Streaming client left after " + client.bytesSent +
                " bytes: " + cause.getClass().getSimpleName() +
                " (" + cause.getMessage() + "); active=" + streamClients.size());
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (Exception ignored) {}
    }

    private static final class StreamClient {
        final Socket socket;
        final OutputStream out;
        long bytesSent;

        StreamClient(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { serverSocket.close(); } catch (Exception ignored) {}
        for (StreamClient client : streamClients) closeSocket(client.socket);
        streamClients.clear();
        acceptor.shutdownNow();
        clients.shutdownNow();
        broadcaster.shutdownNow();
    }
}
