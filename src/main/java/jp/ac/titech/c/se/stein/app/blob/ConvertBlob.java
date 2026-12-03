package jp.ac.titech.c.se.stein.app.blob;

import jp.ac.titech.c.se.stein.core.Context;
import jp.ac.titech.c.se.stein.core.Try;
import jp.ac.titech.c.se.stein.entry.AnyHotEntry;
import jp.ac.titech.c.se.stein.entry.BlobEntry;
import jp.ac.titech.c.se.stein.entry.HotEntry;
import jp.ac.titech.c.se.stein.rewriter.BlobTranslator;
import jp.ac.titech.c.se.stein.rewriter.NameFilter;
import jp.ac.titech.c.se.stein.util.TemporaryFile;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Converts blob content by delegating to an external command or HTTP Web API.
 *
 * <p>With {@code --cmd}, the command line is run by {@code /bin/sh -c}, which receives the
 * filename as {@code $1}; with {@code --no-shell}, it names a program run with no arguments.
 * Either way, the filename is also given in the {@code GIT_STEIN_NAME} environment variable.
 * How the blob goes in and how the result comes out are chosen independently:</p>
 * <ul>
 *   <li>Input: by default, the blob is written to that file in a temporary directory, where
 *       the command runs; with {@code --stdin}, it is piped to stdin instead and no file is
 *       written.</li>
 *   <li>Output: by default, all files left in the temporary directory become the result, so a
 *       command may rename, split, or delete the file; with {@code --stdout}, stdout becomes
 *       the new content of the file.</li>
 * </ul>
 * <p>{@code --filter} is short for {@code --stdin --stdout}; it needs no temporary directory,
 * so the command runs in the current directory. If the command exits with a nonzero status,
 * the blob is left untouched.</p>
 *
 * <p>With {@code --endpoint}, the blob is POSTed to an HTTP endpoint and the response body
 * is used as the result. The filename is sent in the {@code X-Filename} header.</p>
 */
@Slf4j
@ToString
@Command(name = "@convert", description = "Convert blobs via command execution or Web API")
public class ConvertBlob implements BlobTranslator {
    /**
     * The environment variable that gives the command the filename.
     */
    public static final String NAME_VARIABLE = "GIT_STEIN_NAME";

    private static final ExecutorService STDIN_WRITERS = Executors.newCachedThreadPool(r -> {
        final Thread thread = new Thread(r, "convert-stdin");
        thread.setDaemon(true);
        return thread;
    });

    @ArgGroup(multiplicity = "1")
    public ConvertOptions options;

    public static class ConvertOptions {
        @Option(names = "--cmd", paramLabel = "<cmdline>", description = "Command to run",
                required = true)
        protected String cmdline;

        @Option(names = "--endpoint", paramLabel = "<url>", description = "HTTP Web API endpoint",
                required = true)
        protected URL endpoint;
    }

    @Option(names = "--no-shell", negatable = true, description = "with[out] wrapped by /bin/sh -c")
    protected boolean requiresShell = true;

    @Option(names = "--stdin", description = "pass the blob via stdin instead of a file")
    protected boolean isStdin = false;

    @Option(names = "--stdout", description = "take stdout as the new content instead of the files left")
    protected boolean isStdout = false;

    @SuppressWarnings("unused")
    @Option(names = "--filter", description = "filter mode, same as --stdin --stdout")
    protected void setFilter(final boolean isFilter) {
        this.isStdin = isFilter;
        this.isStdout = isFilter;
    }

    @Mixin
    private final NameFilter filter = new NameFilter();

    protected String[] makeCommand(final String name) {
        if (requiresShell) {
            return new String[]{ "/bin/sh", "-c", options.cmdline, "sh", name };
        } else {
            return new String[]{ options.cmdline };
        }
    }

    @Override
    public AnyHotEntry rewriteBlobEntry(final BlobEntry entry, final Context c) {
        if (!filter.accept(entry)) {
            return entry;
        }
        if (options.cmdline != null) {
            return processCommandline(entry, c);
        } else {
            return processEndpoint(entry, c);
        }
    }

    protected AnyHotEntry processCommandline(final BlobEntry entry, final Context c) {
        final boolean needsDirectory = !isStdin || !isStdout;
        try (final TemporaryFile tmp = needsDirectory ? TemporaryFile.directoryOf("_stein") : null) {
            final ProcessBuilder builder = new ProcessBuilder()
                    .command(makeCommand(entry.getName()))
                    .redirectOutput(isStdout ? ProcessBuilder.Redirect.PIPE : ProcessBuilder.Redirect.INHERIT)
                    .redirectError(ProcessBuilder.Redirect.INHERIT);
            builder.environment().put(NAME_VARIABLE, entry.getName());
            if (tmp != null) {
                builder.directory(tmp.getPath().toFile());
                if (!isStdin) {
                    Files.write(tmp.getPath().resolve(entry.getName()), entry.getBlob());
                }
            }

            // execute command
            final Process proc = builder.start();
            final Future<?> writer;
            if (isStdin) {
                writer = STDIN_WRITERS.submit(() -> writeStdin(proc, entry.getBlob()));
            } else {
                proc.getOutputStream().close();
                writer = null;
            }
            final byte[] output = isStdout ? proc.getInputStream().readAllBytes() : null;
            if (writer != null) {
                writer.get();
            }
            final int status = proc.waitFor();
            if (status != 0) {
                log.warn("Command {} exited with status {}, leaving the blob untouched {}", options.cmdline, status, c);
                return entry;
            }

            // collect outputs
            if (isStdout) {
                return entry.update(output);
            }
            try (final Stream<Path> files = Files.list(tmp.getPath())) {
                final List<HotEntry> entries = files.filter(Files::isRegularFile)
                        .map(Try.io(f -> HotEntry.of(entry.getMode(), f.getFileName().toString(), Files.readAllBytes(f))))
                        .collect(Collectors.toList());
                return AnyHotEntry.set(entries);
            }
        } catch (final InterruptedException | IOException | ExecutionException e) {
            log.error(e.getMessage(), e);
            return entry;
        }
    }

    /**
     * Writes the input to the process's stdin and closes it. A command that exits without
     * reading its input is not an error.
     */
    private static void writeStdin(final Process proc, final byte[] input) {
        try (final OutputStream out = proc.getOutputStream()) {
            out.write(input);
        } catch (final IOException e) {
            log.debug("stdin closed before the input was written: {}", e.getMessage());
        }
    }

    protected BlobEntry processEndpoint(final BlobEntry entry, final Context c) {
        try {
            final HttpURLConnection conn = (HttpURLConnection) options.endpoint.openConnection();
            conn.setRequestMethod("POST");
            conn.setAllowUserInteraction(false);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-type", "text/plain");
            conn.setRequestProperty("Accept", "text/plain");
            conn.setRequestProperty("Content-Length", String.valueOf(entry.getBlob().length));
            conn.setRequestProperty("X-Filename", entry.getName());
            try (final OutputStream out = conn.getOutputStream()) {
                out.write(entry.getBlob());
            }
            if (conn.getResponseCode() == 200) {
                try (final InputStream in = conn.getInputStream()) {
                    return entry.update(in.readAllBytes());
                }
            } else {
                log.error("Bad status code in response: {} {} {}", conn.getResponseCode(), conn.getResponseMessage(), c);
                return entry;
            }
        } catch (final IOException e) {
            log.error(e.getMessage(), e);
            return entry;
        }
    }
}
