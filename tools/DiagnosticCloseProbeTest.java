import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;

public class DiagnosticCloseProbeTest {
    private static final InetSocketAddress TARGET = new InetSocketAddress("127.0.0.1", 1);

    public static void main(String[] args) throws Exception {
        String reset = DiagnosticCloseProbe.connectResult(
                new FailingSocket(new SocketException("Connection reset by peer (connect failed)")), TARGET);
        check(reset.startsWith("RESET:"), "reset must be reported separately");
        DiagnosticCloseProbe.assertRejectedAfterExit(reset);

        String refused = DiagnosticCloseProbe.connectResult(
                new FailingSocket(new ConnectException("Connection refused (connect failed)")), TARGET);
        check(refused.startsWith("REFUSED:"), "refusal must be reported separately");
        DiagnosticCloseProbe.assertRejectedAfterExit(refused);

        String connected = DiagnosticCloseProbe.connectResult(new FailingSocket(null), TARGET);
        check(connected.startsWith("CONNECTED "), "successful connection must be reported");
        try {
            DiagnosticCloseProbe.assertRejectedAfterExit(connected);
            throw new AssertionError("successful post-exit connection was accepted");
        } catch (AssertionError expected) {
            check(expected.getMessage().startsWith("unexpected connection outcome"), "wrong assertion");
        }

        SocketException invalidSocket = new SocketException("Connection reset by peer (read failed)");
        try {
            DiagnosticCloseProbe.connectResult(new FailingSocket(invalidSocket), TARGET);
            throw new AssertionError("unrelated socket failure was accepted");
        } catch (SocketException e) {
            check(e == invalidSocket, "unrelated socket failure changed");
        }
        ConnectException invalidConnect = new ConnectException("Network unreachable");
        try {
            DiagnosticCloseProbe.connectResult(new FailingSocket(invalidConnect), TARGET);
            throw new AssertionError("unrelated connect failure was accepted");
        } catch (ConnectException e) {
            check(e == invalidConnect, "unrelated connect failure changed");
        }
        SocketTimeoutException timeout = new SocketTimeoutException("connect timed out");
        try {
            DiagnosticCloseProbe.connectResult(new FailingSocket(timeout), TARGET);
            throw new AssertionError("timeout was accepted");
        } catch (SocketTimeoutException e) {
            check(e == timeout, "timeout changed");
        }
        System.out.println("DiagnosticCloseProbe contract passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class FailingSocket extends Socket {
        private final java.io.IOException failure;

        FailingSocket(java.io.IOException failure) {
            this.failure = failure;
        }

        @Override public void connect(SocketAddress endpoint, int timeout) throws java.io.IOException {
            if (failure != null) throw failure;
        }
    }
}
