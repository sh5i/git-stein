package jp.ac.titech.c.se.stein.jgit;

import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.internal.storage.commitgraph.CommitGraph;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.util.RawParseUtils;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The replace refs ({@code refs/replace/<id>}, as made by {@code git replace}) and grafts
 * ({@code info/grafts}, their deprecated predecessor) of a repository, which JGit does not honor.
 * A reader wrapped by {@link #wrap} honors them as git does: a replaced object is read with its
 * replacement's content, and a grafted commit with the parents its graft gives. A graft applies to
 * a commit by its original id and overrides the parents of its replacement, and a replacement
 * that is itself replaced is followed.
 */
@Slf4j
public class Replacements {
    /**
     * The ref prefix under which git keeps replace refs.
     */
    public static final String R_REPLACE = "refs/replace/";

    /**
     * The path of the grafts file, relative to the git directory.
     */
    public static final String GRAFTS = "info/grafts";

    private final Map<ObjectId, ObjectId> replacements;

    private final Map<ObjectId, List<ObjectId>> grafts;

    private Replacements(final Map<ObjectId, ObjectId> replacements, final Map<ObjectId, List<ObjectId>> grafts) {
        this.replacements = replacements;
        this.grafts = grafts;
    }

    /**
     * Reads the replace refs and grafts of the given repository.
     */
    public static Replacements read(final Repository repo) {
        try {
            final Replacements result = new Replacements(readReplacements(repo), readGrafts(repo));
            log.info("Replacing {} objects and grafting {} commits of {}",
                    result.replacements.size(), result.grafts.size(), repo.getDirectory());
            return result;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Reads the replace refs of the given repository, mapping each replaced object to its
     * replacement.
     */
    private static Map<ObjectId, ObjectId> readReplacements(final Repository repo) throws IOException {
        final Map<ObjectId, ObjectId> result = new HashMap<>();
        for (final Ref ref : repo.getRefDatabase().getRefsByPrefix(R_REPLACE)) {
            final String name = ref.getName().substring(R_REPLACE.length());
            if (ref.isSymbolic() || !ObjectId.isId(name)) {
                log.warn("Ignore a replace ref not naming an object id: {}", ref.getName());
            } else {
                result.put(ObjectId.fromString(name), ref.getObjectId().copy());
            }
        }
        return result;
    }

    /**
     * Reads the grafts file of the given repository, mapping each grafted commit to its parents.
     * Each line of the file is a commit id followed by the ids of its parents.
     */
    private static Map<ObjectId, List<ObjectId>> readGrafts(final Repository repo) throws IOException {
        final Map<ObjectId, List<ObjectId>> result = new HashMap<>();
        final File dir = repo.getDirectory();
        final File file = dir != null ? new File(dir, GRAFTS) : null;
        if (file == null || !file.isFile()) {
            return result;
        }
        for (final String line : Files.readAllLines(file.toPath())) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            final List<ObjectId> ids = new ArrayList<>();
            for (final String token : line.trim().split("\\s+")) {
                if (ObjectId.isId(token)) {
                    ids.add(ObjectId.fromString(token));
                } else {
                    log.warn("Ignore a malformed graft: {}", line);
                    ids.clear();
                    break;
                }
            }
            if (!ids.isEmpty()) {
                result.put(ids.get(0), ids.subList(1, ids.size()));
            }
        }
        return result;
    }

    /**
     * Wraps the given reader so that it honors the replacements and grafts.
     */
    public ObjectReader wrap(final ObjectReader reader) {
        return new Reader(reader);
    }

    /**
     * Follows the replacements from the given object, returning the object whose content it has.
     */
    public ObjectId resolve(final AnyObjectId id) {
        ObjectId result = id.toObjectId();
        // a chain through n replacements takes n + 1 lookups to reach its end
        for (int i = 0; i <= replacements.size(); i++) {
            final ObjectId next = replacements.get(result);
            if (next == null) {
                return result;
            }
            result = next;
        }
        throw new IllegalStateException("Replace refs form a cycle at " + id.name());
    }

    /**
     * Rebuilds a raw commit with its parent lines replaced by the given parents.
     */
    static byte[] withParents(final byte[] raw, final List<ObjectId> parents) {
        // the tree line comes first, then the parent lines
        final int treeEnd = RawParseUtils.nextLF(raw, 0);
        int rest = treeEnd;
        while (RawParseUtils.match(raw, rest, Constants.encodeASCII("parent ")) >= 0) {
            rest = RawParseUtils.nextLF(raw, rest);
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        out.write(raw, 0, treeEnd);
        for (final ObjectId parent : parents) {
            out.writeBytes(("parent " + parent.name() + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        out.write(raw, rest, raw.length - rest);
        return out.toByteArray();
    }

    /**
     * A reader that honors the replacements and grafts.
     */
    private class Reader extends ObjectReader.Filter {
        private final ObjectReader delegate;

        Reader(final ObjectReader delegate) {
            this.delegate = delegate;
        }

        @Override
        protected ObjectReader delegate() {
            return delegate;
        }

        @Override
        public ObjectReader newReader() {
            return new Reader(delegate.newReader());
        }

        @Override
        public ObjectLoader open(final AnyObjectId id) throws IOException {
            return graft(id, delegate.open(Replacements.this.resolve(id)));
        }

        @Override
        public ObjectLoader open(final AnyObjectId id, final int typeHint) throws IOException {
            return graft(id, delegate.open(Replacements.this.resolve(id), typeHint));
        }

        private ObjectLoader graft(final AnyObjectId id, final ObjectLoader loader) throws IOException {
            final List<ObjectId> parents = grafts.get(id.toObjectId());
            if (parents == null || loader.getType() != Constants.OBJ_COMMIT) {
                return loader;
            }
            return new ObjectLoader.SmallObject(Constants.OBJ_COMMIT, withParents(loader.getCachedBytes(), parents));
        }

        /**
         * Hides the commit-graph, whose parents are those before replacement.
         */
        @Override
        public Optional<CommitGraph> getCommitGraph() {
            return Optional.empty();
        }
    }
}
