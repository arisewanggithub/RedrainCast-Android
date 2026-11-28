import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Run with java tools/DiagnosticCloseProbe.java [trials] [settleMs] on the target JDK and OS. */
public class DiagnosticCloseProbe {
    public static void main(String[] args) throws Exception {
        int trials = args.length == 0 ? 1 : Integer.parseInt(args[0]);
        int settleMs = args.length < 2 ? 50 : Integer.parseInt(args[1]);
        if (trials < 1 || trials > 10000) throw new IllegalArgumentException("trials must be 1..10000");
        if (settleMs < 0 || settleMs > 1000) throw new IllegalArgumentException("settleMs must be 0..1000");
        System.out.printf("os=%s %s arch=%s java=%s vendor=%s trials=%d settleMs=%d%n",
                System.getProperty("os.name"), System.getProperty("os.version"),
                System.getProperty("os.arch"), System.getProperty("java.version"),
                System.getProperty("java.vendor"), trials, settleMs);
        for (int i = 1; i <= trials; i++) runTrial(i, settleMs);
    }

    private static void runTrial(int trial, int settleMs) throws Exception {
        InetAddress address = InetAddress.getByName("127.0.0.1");
        try (ServerSocket server = new ServerSocket();
             Socket immediate = new Socket();
             Socket afterExit = new Socket()) {
            server.bind(new InetSocketAddress(address, 0), 3);
            int port = server.getLocalPort();
            immediate.bind(new InetSocketAddress(address, 0));
            afterExit.bind(new InetSocketAddress(address, 0));
            if (immediate.getLocalPort() == port || afterExit.getLocalPort() == port)
                throw new AssertionError("probe source port matches listener port");
            String immediateSource = immediate.getLocalSocketAddress().toString();
            String afterExitSource = afterExit.getLocalSocketAddress().toString();

            CountDownLatch entering = new CountDownLatch(1);
            CountDownLatch exited = new CountDownLatch(1);
            AtomicLong exitAt = new AtomicLong();
            AtomicReference<String> acceptResult = new AtomicReference<>("not finished");
            Thread accept = new Thread(() -> {
                entering.countDown();
                try (Socket socket = server.accept()) {
                    acceptResult.set("accepted local=" + socket.getLocalSocketAddress()
                            + " remote=" + socket.getRemoteSocketAddress());
                } catch (IOException e) {
                    acceptResult.set(e.getClass().getName() + ": " + e.getMessage());
                } finally {
                    exitAt.set(System.nanoTime());
                    exited.countDown();
                }
            }, "diagnostic-close-probe-accept");
            accept.setDaemon(true);
            accept.start();
            if (!entering.await(3, TimeUnit.SECONDS)) throw new AssertionError("accept did not start");
            if (exited.await(settleMs, TimeUnit.MILLISECONDS))
                throw new AssertionError("accept exited before close: " + acceptResult.get());
            StackTraceElement[] frames = accept.getStackTrace();
            boolean inNativeIo = Arrays.stream(frames).anyMatch(frame ->
                    frame.isNativeMethod() && frame.getClassName().startsWith("sun.nio.ch."));
            String stack = Arrays.toString(frames);
            long closeStart = System.nanoTime();
            server.close();
            long closeReturn = System.nanoTime();
            long probeStart = System.nanoTime();
            String immediateResult = connectResult(immediate, new InetSocketAddress(address, port));
            long probeEnd = System.nanoTime();
            if (!exited.await(3, TimeUnit.SECONDS)) throw new AssertionError("accept did not exit");
            String afterResult = connectResult(afterExit, new InetSocketAddress(address, port));
            System.out.printf("trial=%d listener=%s:%d source=%s afterExitSource=%s closeStart=%d closeReturn=%d "
                            + "probeStart=%d probeEnd=%d acceptExit=%d immediate=%s afterExit=%s "
                            + "acceptResult=%s inNativeIoBeforeClose=%s acceptStackBeforeClose=%s%n",
                    trial, address.getHostAddress(), port, immediateSource, afterExitSource,
                    closeStart, closeReturn, probeStart, probeEnd, exitAt.get(), immediateResult,
                    afterResult, acceptResult.get(), inNativeIo, stack);
            assertRejectedAfterExit(afterResult);
        }
    }

    static String connectResult(Socket socket, InetSocketAddress target) throws IOException {
        try {
            socket.connect(target, 1000);
            return "CONNECTED local=" + socket.getLocalSocketAddress()
                    + " remote=" + socket.getRemoteSocketAddress();
        } catch (ConnectException e) {
            if (e.getMessage() == null || !e.getMessage().startsWith("Connection refused")) throw e;
            return "REFUSED: " + e;
        } catch (SocketException e) {
            if (!"Connection reset by peer (connect failed)".equals(e.getMessage())) throw e;
            return "RESET: " + e;
        }
    }

    static void assertRejectedAfterExit(String result) {
        if (!result.startsWith("REFUSED:") && !result.startsWith("RESET:"))
            throw new AssertionError("unexpected connection outcome after accept exited: " + result);
    }
}
