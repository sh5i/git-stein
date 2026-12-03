package jp.ac.titech.c.se.stein.app.blob;

import com.sun.net.httpserver.HttpServer;
import jp.ac.titech.c.se.stein.core.Context;
import jp.ac.titech.c.se.stein.entry.AnyHotEntry;
import jp.ac.titech.c.se.stein.entry.BlobEntry;
import jp.ac.titech.c.se.stein.entry.HotEntry;
import jp.ac.titech.c.se.stein.util.ProcessRunner;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class ConvertBlobTest {
    static final Context C = Context.init();

    @Test
    public void testMakeCommandWithShell() {
        final ConvertBlob convert = new ConvertBlob();
        convert.options = new ConvertBlob.ConvertOptions();
        convert.options.cmdline = "wc -l";
        convert.requiresShell = true;

        final String[] cmd = convert.makeCommand("hello.txt");
        assertArrayEquals(new String[]{"/bin/sh", "-c", "wc -l", "sh", "hello.txt"}, cmd);
    }

    @Test
    public void testMakeCommandWithoutShell() {
        final ConvertBlob convert = new ConvertBlob();
        convert.options = new ConvertBlob.ConvertOptions();
        convert.options.cmdline = "wc";
        convert.requiresShell = false;

        final String[] cmd = convert.makeCommand("hello.txt");
        assertArrayEquals(new String[]{"wc"}, cmd);
    }

    @Test
    public void testFilterMode() {
        assumeTrue(ProcessRunner.isAvailable("tr"), "tr not available");

        final ConvertBlob convert = new ConvertBlob();
        convert.options = new ConvertBlob.ConvertOptions();
        convert.options.cmdline = "tr a-z A-Z";
        convert.requiresShell = true;
        convert.setFilter(true);

        final BlobEntry entry = HotEntry.ofBlob("hello.txt", "hello");
        final AnyHotEntry result = convert.rewriteBlobEntry(entry, C);

        assertEquals(1, result.size());
        assertEquals("HELLO", result.asBlob().getContent());
    }

    static ConvertBlob command(final String cmdline, final boolean isStdin, final boolean isStdout) {
        final ConvertBlob convert = new ConvertBlob();
        convert.options = new ConvertBlob.ConvertOptions();
        convert.options.cmdline = cmdline;
        convert.isStdin = isStdin;
        convert.isStdout = isStdout;
        return convert;
    }

    @Test
    public void testInputAndOutputModes() {
        final BlobEntry entry = HotEntry.ofBlob("hello.txt", "hello");

        // file in, files out: whatever is left in the directory
        final AnyHotEntry renamed = command("mv \"$1\" \"$1.bak\"", false, false).rewriteBlobEntry(entry, C);
        assertEquals(1, renamed.size());
        assertEquals("hello.txt.bak", renamed.asBlob().getName());
        assertEquals("hello", renamed.asBlob().getContent());

        // file in, stdout out
        final AnyHotEntry upper = command("tr a-z A-Z < \"$1\"", false, true).rewriteBlobEntry(entry, C);
        assertEquals("hello.txt", upper.asBlob().getName());
        assertEquals("HELLO", upper.asBlob().getContent());

        // stdin in, files out: the input file is not placed in the directory
        final AnyHotEntry extracted = command("cat > out.txt", true, false).rewriteBlobEntry(entry, C);
        assertEquals(1, extracted.size());
        assertEquals("out.txt", extracted.asBlob().getName());
        assertEquals("hello", extracted.asBlob().getContent());

        // the filename is $1 in every mode, and also in the environment
        final AnyHotEntry named = command("printf %s \"$1\"", true, true).rewriteBlobEntry(entry, C);
        assertEquals("hello.txt", named.asBlob().getContent());
        final AnyHotEntry fromEnv = command("printf %s \"$GIT_STEIN_NAME\"", true, true).rewriteBlobEntry(entry, C);
        assertEquals("hello.txt", fromEnv.asBlob().getContent());
    }

    @Test
    public void testNoShellRunsWithoutArguments() {
        assumeTrue(ProcessRunner.isAvailable("cat"), "cat not available");

        final ConvertBlob convert = command("cat", true, true);
        convert.requiresShell = false;
        final BlobEntry entry = HotEntry.ofBlob("hello.txt", "hello");
        assertEquals("hello", convert.rewriteBlobEntry(entry, C).asBlob().getContent());
    }

    @Test
    public void testCommandIgnoringStdin() {
        final BlobEntry entry = HotEntry.ofBlob("big.txt", "x".repeat(1 << 20));
        assertEquals("done", command("printf done", true, true).rewriteBlobEntry(entry, C).asBlob().getContent());
    }

    @Test
    public void testFailureLeavesBlobUntouched() {
        final BlobEntry entry = HotEntry.ofBlob("hello.txt", "hello");
        assertSame(entry, command("exit 1", true, true).rewriteBlobEntry(entry, C));
        assertSame(entry, command("rm \"$1\"; exit 1", false, false).rewriteBlobEntry(entry, C));
    }

    @Test
    public void testEndpointMode() throws Exception {
        // start a simple HTTP server that echoes the body uppercased
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final int port = server.getAddress().getPort();
        server.createContext("/convert", exchange -> {
            final byte[] body = exchange.getRequestBody().readAllBytes();
            final byte[] response = new String(body, StandardCharsets.UTF_8)
                    .toUpperCase().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        try {
            final ConvertBlob convert = new ConvertBlob();
            convert.options = new ConvertBlob.ConvertOptions();
            convert.options.endpoint = new URL("http://127.0.0.1:" + port + "/convert");

            final BlobEntry entry = HotEntry.ofBlob("hello.txt", "hello");
            final AnyHotEntry result = convert.rewriteBlobEntry(entry, C);

            assertEquals(1, result.size());
            assertEquals("HELLO", result.asBlob().getContent());
        } finally {
            server.stop(0);
        }
    }
}
