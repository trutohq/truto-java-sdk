package one.truto.sdk;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A scripted HTTP/1.1 server on a plain socket. Unlike {@link MockServer} it can hang up after it
 * has read a whole request, which is what a create with a lost answer looks like. It counts every
 * request that arrived in full.
 */
final class CountingServer implements AutoCloseable {
    /** What to do with one request. */
    static final class Reply {
        final String head;
        final String body;
        final boolean hangUp;
        final boolean silent;

        private Reply(String head, String body, boolean hangUp, boolean silent) {
            this.head = head;
            this.body = body;
            this.hangUp = hangUp;
            this.silent = silent;
        }
    }

    /** One request as it arrived. */
    static final class Arrival {
        final String requestLine;
        final List<String> headers;
        final String body;

        Arrival(String requestLine, List<String> headers, String body) {
            this.requestLine = requestLine;
            this.headers = headers;
            this.body = body;
        }

        String header(String name) {
            return CountingServer.header(headers, name);
        }
    }

    private final ServerSocket server;
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<Arrival> arrivals = new CopyOnWriteArrayList<>();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private volatile Reply fallback = hangUp();

    CountingServer() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::accept, "counting-server");
        t.setDaemon(true);
        t.start();
    }

    /** Answers with a status and a JSON body. Extra headers are "Name: value" lines. */
    static Reply json(int status, String body, String... headers) {
        StringBuilder head = new StringBuilder("HTTP/1.1 " + status + " X\r\nContent-Type: application/json\r\n");
        for (String h : headers) {
            head.append(h).append("\r\n");
        }
        return new Reply(head.toString(), body, false, false);
    }

    /** Reads the request, then closes the connection without an answer. */
    static Reply hangUp() {
        return new Reply("", "", true, false);
    }

    /** Reads the request and never answers. */
    static Reply silent() {
        return new Reply("", "", false, true);
    }

    /** The next answers, in order. After the last one, that one again for every further request. */
    CountingServer script(Reply... next) {
        replies.clear();
        arrivals.clear();
        for (Reply r : next) {
            replies.add(r);
        }
        fallback = next[next.length - 1];
        return this;
    }

    String url() {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    int count() {
        return arrivals.size();
    }

    List<Arrival> arrivals() {
        return arrivals;
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                sockets.add(s);
                Thread t = new Thread(() -> serve(s), "counting-connection");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket s) {
        try (Socket socket = s) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            while (true) {
                String requestLine = line(in);
                if (requestLine == null) {
                    return;
                }
                List<String> headers = new ArrayList<>();
                for (String h = line(in); h != null && !h.isEmpty(); h = line(in)) {
                    headers.add(h);
                }
                String length = header(headers, "Content-Length");
                byte[] body = in.readNBytes(length == null ? 0 : Integer.parseInt(length));
                Reply r = replies.poll();
                if (r == null) {
                    r = fallback;
                }
                arrivals.add(new Arrival(requestLine, headers, new String(body, StandardCharsets.UTF_8)));
                if (r.hangUp) {
                    return;
                }
                if (r.silent) {
                    in.read();
                    return;
                }
                byte[] out = r.body.getBytes(StandardCharsets.UTF_8);
                socket.getOutputStream().write((r.head + "Content-Length: " + out.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(out);
                socket.getOutputStream().flush();
            }
        } catch (IOException ignored) {
            // the client went away
        }
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) {
                return null;
            }
            if (c != '\r') {
                out.write(c);
            }
        }
        return out.toString(StandardCharsets.US_ASCII);
    }

    private static String header(List<String> headers, String name) {
        String prefix = name.toLowerCase(Locale.ROOT) + ":";
        for (String h : headers) {
            if (h.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                return h.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    @Override
    public void close() throws IOException {
        server.close();
        for (Socket s : sockets) {
            s.close();
        }
    }
}
