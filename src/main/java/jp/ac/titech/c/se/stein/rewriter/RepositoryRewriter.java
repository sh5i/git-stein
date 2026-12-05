package jp.ac.titech.c.se.stein.rewriter;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import com.google.common.cache.CacheBuilder;
import jp.ac.titech.c.se.stein.core.*;
import jp.ac.titech.c.se.stein.core.cache.*;
import jp.ac.titech.c.se.stein.util.Progress;
import jp.ac.titech.c.se.stein.util.RawGitObjectCodec;
import jp.ac.titech.c.se.stein.entry.*;
import jp.ac.titech.c.se.stein.jgit.RevWalk;
import lombok.Getter;
import lombok.Setter;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jp.ac.titech.c.se.stein.Application.Config;
import jp.ac.titech.c.se.stein.core.Context.Key;

/**
 * The core rewriting engine that copies a Git repository while transforming its contents.
 * Subclasses override hook methods to customize the transformation.
 *
 * <p>The main entry point is {@link #rewrite(Context)}, which walks the source repository's
 * commits, rewrites trees and blobs, writes new commits to the target, and updates refs.</p>
 */
public class RepositoryRewriter implements RewriterCommand {
    private static final Logger log = LoggerFactory.getLogger(RepositoryRewriter.class);

    protected static final ObjectId ZERO = ObjectId.zeroId();

    /**
     * Entry-to-entries mapping. When {@code --cache} is disabled, uses an in-memory
     * Guava Cache with LRU eviction. When enabled, uses a persistent MVStore map.
     */
    protected Map<Entry, AnyColdEntry> entryMapping;

    private final AtomicLong blobCacheHits = new AtomicLong();
    private final AtomicLong blobCacheMisses = new AtomicLong();
    private final AtomicLong treeCacheHits = new AtomicLong();
    private final AtomicLong treeCacheMisses = new AtomicLong();

    /**
     * The number of commits to rewrite, counted before rewriting in parallel; 0 if not counted.
     */
    private long commitCount = 0;

    private static final int BYTES_PER_ENTRY = 300;

    private static Map<Entry, AnyColdEntry> createEntryMapping(long memoryBudget) {
        final long maxWeight = Math.max(1000, memoryBudget / BYTES_PER_ENTRY);
        return CacheBuilder.newBuilder()
                .maximumWeight(maxWeight)
                .weigher((Entry k, AnyColdEntry v) -> v.size())
                .build()
                .asMap();
    }

    /**
     * Root tree-to-tree mapping.
     */
    protected Map<ObjectId, ObjectId> rootTreeMapping = new ConcurrentHashMap<>();

    /**
     * Commit-to-commit mapping.
     */
    protected final CommitMapping commitMapping = new CommitMapping();

    /**
     * Tag-to-tag mapping.
     */
    protected final Map<ObjectId, ObjectId> tagMapping = new HashMap<>();

    /**
     * Ref-to-ref mapping.
     */
    protected Map<RefEntry, RefEntry> refEntryMapping = new HashMap<>();

    /**
     * Notes ref for the immediate source commit ID (for incremental transformation).
     */
    public static final String R_NOTES_PREV = "refs/notes/git-stein-prev";

    /**
     * Notes ref for the original source commit ID (through the chain).
     */
    public static final String R_NOTES_ORIG = "refs/notes/git-stein-orig";

    @Getter
    protected RepositoryAccess source, target;

    /**
     * Whether source is a chained transformation (has git-stein-orig notes).
     */
    private boolean isChained = false;

    /**
     * Notes for prev (always the immediate source commit ID).
     */
    private NoteObjectIdMap prevNotes;

    /**
     * Notes for orig (forwarded from source, or same as prev for single).
     */
    private NoteObjectIdMap origNotes;

    /**
     * Source's orig notes (for chain forwarding). Cached at initialization.
     */
    private NoteObjectIdMap sourceOrigNotes;

    protected boolean isOverwriting = false;

    protected boolean isSharingObjects = false;

    /**
     * Whether this run owns the target's head and tag set, pruning refs it does not produce (an
     * in-place or staging target) rather than only adding to them (a separate output repository).
     */
    protected boolean isAuthoritativeRefs = false;

    /**
     * Whether this run records original-commit notes. Only a non-in-place rewrite with notes enabled
     * tracks notes; an in-place (overwriting) rewrite or {@code --no-notes} does not.
     */
    protected boolean isTrackingNotes = false;

    protected boolean isPathSensitive = false;

    /**
     * The source refs to rewrite: their tips seed the walk and they form the carry-set written to
     * the target. Injected by the caller (see {@link #useDefaultScope()}).
     */
    @Setter
    protected List<RefEntry> scope;

    @Setter
    protected Config config;

    protected PersistentEntryCache entryCache;

    public void initialize(final Repository sourceRepo, final Repository targetRepo) {
        initialize(sourceRepo, RefNamespace.ROOT, targetRepo, RefNamespace.ROOT);
    }

    public void initialize(final Repository sourceRepo, final RefNamespace sourceNamespace,
                           final Repository targetRepo, final RefNamespace targetNamespace) {
        source = new RepositoryAccess(sourceRepo, sourceNamespace);
        target = new RepositoryAccess(targetRepo, targetNamespace);
        isSharingObjects = sourceRepo == targetRepo;
        isOverwriting = isSharingObjects && sourceNamespace.equals(targetNamespace);
        isAuthoritativeRefs = isOverwriting || !targetNamespace.isRoot();
        if (config.isDryRunning) {
            source.setDryRunning(true);
            target.setDryRunning(true);
        }
        isTrackingNotes = config.isAddingNotes && !isOverwriting;
        if (isTrackingNotes) {
            isChained = source.getRef(R_NOTES_ORIG) != null;
            prevNotes = new NoteObjectIdMap(target.readNotes(R_NOTES_PREV), target);
            if (isChained) {
                origNotes = new NoteObjectIdMap(target.readNotes(R_NOTES_ORIG), target);
                sourceOrigNotes = new NoteObjectIdMap(source.readNotes(R_NOTES_ORIG), source);
            } else {
                origNotes = prevNotes;
            }
            commitMapping.restoreFromTarget(target, R_NOTES_PREV);
        }
        final long budget = config.entryMappingMemory >= 0 ? config.entryMappingMemory : Runtime.getRuntime().maxMemory() / 4;
        if (config.isCachingEnabled) {
            entryCache = new PersistentEntryCache(targetRepo, budget);
            entryMapping = entryCache.getEntryMapping();
        } else {
            entryMapping = createEntryMapping(budget);
        }
    }

    public void rewrite(final Context c) {
        final Context uc = c.with(Key.rewriter, this);
        setUp(uc);
        try (final RevWalk walk = prepareRevisionWalk(uc)) {
            if (config.nthreads >= 2) {
                rewriteRootTrees(walk, uc);
                Try.io(walk::memoReset);
            }
            rewriteCommits(walk, uc);
            updateRefs(uc);
            if (isTrackingNotes) {
                final ObjectId prev = prevNotes.write(R_NOTES_PREV, uc);
                final ObjectId orig;
                if (isChained) {
                    orig = origNotes.write(R_NOTES_ORIG, uc);
                } else {
                    // Single transformation: orig = prev, share the same ref
                    orig = prev;
                    target.applyRefUpdate(RefEntry.of(R_NOTES_ORIG, orig));
                }
                // Default notes = orig (for git log display)
                target.applyRefUpdate(RefEntry.of(Constants.R_NOTES_COMMITS, orig));
            }
        } finally {
            final long blobHit = blobCacheHits.get(), blobMiss = blobCacheMisses.get();
            final long treeHit = treeCacheHits.get(), treeMiss = treeCacheMisses.get();
            final long blobTotal = blobHit + blobMiss, treeTotal = treeHit + treeMiss, total = blobTotal + treeTotal;
            if (total > 0) {
                final long hits = blobHit + treeHit;
                log.info("Entry mapping cache hit: blob {}/{} ({}%), tree {}/{} ({}%), total {}/{} ({}%)",
                        blobHit, blobTotal, String.format("%.1f", blobTotal > 0 ? blobHit * 100.0 / blobTotal : 0),
                        treeHit, treeTotal, String.format("%.1f", treeTotal > 0 ? treeHit * 100.0 / treeTotal : 0),
                        hits, total, String.format("%.1f", hits * 100.0 / total));
                log.info("Entry mapping size: {}, root tree mapping size: {}", entryMapping.size(), rootTreeMapping.size());
            }
            if (entryCache != null) {
                entryCache.close();
            }
            cleanUp(uc);
        }
    }

    protected void setUp(final Context c) {}

    /**
     * Rewrites all commits.
     */
    protected void rewriteCommits(final RevWalk walk, final Context c) {
        target.openInserter(ins -> {
            final Context uc = c.with(Key.inserter, ins);
            final Progress progress = new Progress("Rewriting commits", commitCount);
            try (walk) {
                for (final RevCommit commit : walk) {
                    rewriteCommit(commit, uc);
                    commit.disposeBody();
                    progress.tick();
                }
            }
            progress.finish();
        });
    }

    /**
     * Rewrites all root trees.
     */
    protected void rewriteRootTrees(final RevWalk walk, final Context c) {
        final Map<Long, Context> cxts = new ConcurrentHashMap<>();

        // Count commits without closing the walk
        long count = 0;
        for (final RevCommit ignored : walk) {
            count++;
        }
        Try.io(walk::memoReset);
        log.info("Parallel rewriting: {} commits with {} threads", count, config.nthreads);
        commitCount = count;
        final Progress progress = new Progress("Rewriting root trees", count);

        final AtomicInteger workers = new AtomicInteger();
        final ForkJoinPool pool = new ForkJoinPool(config.nthreads, p -> {
            final ForkJoinWorkerThread thread = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(p);
            thread.setName(String.format("w%02d", workers.incrementAndGet()));
            return thread;
        }, null, false);
        try {
            final int characteristics = Spliterator.DISTINCT | Spliterator.IMMUTABLE | Spliterator.NONNULL | Spliterator.SIZED;
            final Spliterator<RevCommit> split = Spliterators.spliterator(walk.iterator(), count, characteristics);
            pool.submit(() -> {
                final Stream<RevCommit> stream = StreamSupport.stream(split, true);
                stream.forEach(commit -> {
                    final long id = Thread.currentThread().getId();
                    final Context uc = cxts.computeIfAbsent(id, k -> c.with(Key.inserter, target.getInserter()));
                    final Context uuc = uc.with(Key.rev, commit, Key.commit, commit);
                    resolveRootTree(commit.getTree().getId(), uuc);
                    progress.tick();
                });
            }).join();
            progress.finish();
        } finally {
            log.debug("Pool stats: steal={}, threads={}", pool.getStealCount(), cxts.size());
            pool.shutdown();
        }

        // finalize
        for (final Context uc : cxts.values()) {
            uc.getInserter().close();
        }
    }

    /**
     * Prepares the revision walk.
     */
    protected RevWalk prepareRevisionWalk(final Context c) {
        final RevWalk walk = source.walk();
        Try.io(c, () -> {
            for (final ObjectId id : collectStarts(c)) {
                walk.memoMarkStart(id);
            }
            for (final ObjectId id : collectUninterestings(c)) {
                walk.memoMarkUninteresting(id);
            }
        });
        return walk;
    }

    /**
     * Collects the set of commit Ids used as start points.
     */
    protected Collection<ObjectId> collectStarts(@SuppressWarnings("unused") final Context c) {
        final List<ObjectId> result = new ArrayList<>();
        for (final RefEntry ref : scope) {
            final ObjectId commitId = source.getRefTarget(ref);
            if (source.getObjectType(commitId) == Constants.OBJ_COMMIT) {
                log.debug("Ref {}: added as a start point (commit: {})", ref.name, commitId.name());
                result.add(commitId);
            } else {
                log.debug("Ref {}: non-commit; skipped (commit: {})", ref.name, commitId.name());
            }
        }
        return result;
    }

    /**
     * Sets {@link #scope} to the default: every branch, tag, and HEAD of the source.
     */
    public void useDefaultScope() {
        setScope(defaultScope(source));
    }

    /**
     * The default scope of the given repository: its branches, tags, and HEAD.
     */
    public static List<RefEntry> defaultScope(final RepositoryAccess ra) {
        return ra.getRefs().stream().filter(ref -> isDefaultScopeRef(ref.name)).collect(Collectors.toList());
    }

    private static boolean isDefaultScopeRef(final String name) {
        return name.equals(Constants.HEAD) || name.startsWith(Constants.R_HEADS) || name.startsWith(Constants.R_TAGS);
    }

    /**
     * Collects the set of commit Ids used as uninteresting points.
     */
    protected Collection<ObjectId> collectUninterestings(@SuppressWarnings("unused") final Context c) {
        final List<ObjectId> tips = commitMapping.getPreviousSourceTips();
        if (!tips.isEmpty()) {
            log.info("Using {} previous source tips as uninteresting points", tips.size());
        }
        return tips;
    }

    /**
     * Rewrites a commit.
     *
     * @param commit target commit.
     * @return the object ID of the rewritten commit
     */
    @SuppressWarnings("UnusedReturnValue")
    protected ObjectId rewriteCommit(final RevCommit commit, final Context c) {
        final Context uc = c.with(Key.rev, commit, Key.commit, commit);
        final ObjectId[] parentIds = rewriteParents(commit.getParents(), uc);
        final ObjectId treeId = resolveRootTree(commit.getTree().getId(), uc);
        final PersonIdent origAuthor = commit.getAuthorIdent();
        final PersonIdent origCommitter = commit.getCommitterIdent();
        final String origMessage = commit.getFullMessage();
        final PersonIdent author = rewriteAuthor(origAuthor, uc);
        final PersonIdent committer = rewriteCommitter(origCommitter, uc);
        final String msg = rewriteCommitMessage(origMessage, uc);
        ObjectId newId;
        if (config.isRewritingExtraAttributes) {
            final Charset enc = commit.getEncoding();
            // Preserve original bytes for unchanged fields so legacy encodings (e.g. a Latin-1
            // author name with no encoding header) survive byte-for-byte; re-serialize only when
            // the rewriter actually changed the value.
            final byte[] authorBytes = author.equals(origAuthor) ? RawGitObjectCodec.rawAuthor(commit) : author.toExternalString().getBytes(enc);
            final byte[] committerBytes = committer.equals(origCommitter) ? RawGitObjectCodec.rawCommitter(commit) : committer.toExternalString().getBytes(enc);
            final byte[] msgBytes = msg.equals(origMessage) ? RawGitObjectCodec.rawMessage(commit) : msg.getBytes(enc);
            final CommitHeaders headers = rewriteExtraHeaders(
                    new CommitHeaders(RawGitObjectCodec.extractExtraHeaders(commit)), uc);
            newId = target.writeCommit(parentIds, treeId, authorBytes, committerBytes, headers.toBytes(), msgBytes, uc);
        } else {
            newId = target.writeCommit(parentIds, treeId, author, committer, msg, uc);
        }

        final ObjectId oldId = commit.getId().copy();
        commitMapping.put(oldId, newId);
        log.debug("Rewrite commit: {} -> {} {}", oldId.name(), newId.name(), c);

        if (isTrackingNotes) {
            prevNotes.add(newId, oldId, uc);
            if (isChained) {
                final ObjectId origId = sourceOrigNotes.get(oldId);
                origNotes.add(newId, origId != null ? origId : oldId, uc);
            }
        }
        return newId;
    }


    /**
     * Rewrites the parents of a commit.
     */
    protected ObjectId[] rewriteParents(final ObjectId[] parents, final Context c) {
        final ObjectId[] result = new ObjectId[parents.length];
        for (int i = 0; i < parents.length; i++) {
            final ObjectId parent = parents[i];
            final ObjectId newParent = commitMapping.get(parent);
            if (newParent == null) {
                log.warn("Parent commit has not rewritten yet: {} {}", parent.name(), c);
                result[i] = parent;
            } else {
                result[i] = newParent;
            }
        }
        return result;
    }

    /**
     * Rewrites a root tree, memoizing and logging the result keyed by the input tree id. Mirrors
     * the {@link #resolveRefEntry} wrapper over {@link #rewriteRefEntry}.
     */
    protected ObjectId resolveRootTree(final ObjectId treeId, final Context c) {
        final ObjectId cache = rootTreeMapping.get(treeId);
        if (cache != null) {
            return cache;
        }
        final ObjectId newId = rewriteRootTree(treeId, c);
        log.debug("Rewrite root tree: {} -> {} {}", treeId.name(), newId.name(), c);
        rootTreeMapping.put(treeId, newId);
        return newId;
    }

    /**
     * Produces the rewritten root tree id from the given tree, without logging or caching. Override
     * this to change which tree's content becomes the root (for example re-rooting at a
     * subdirectory) while keeping the input-keyed logging and caching in {@link #resolveRootTree}.
     */
    protected ObjectId rewriteRootTree(final ObjectId treeId, final Context c) {
        // A root tree is represented as a special entry whose name is "/"
        final Entry root = Entry.of(FileMode.TREE.getBits(), "", treeId, isPathSensitive ? "" : null);
        final AnyColdEntry newRoot = entryResolver.resolve(root, c);
        return newRoot instanceof AnyColdEntry.Empty ? target.writeTree(Collections.emptyList(), c) : ((Entry) newRoot).id;
    }

    /**
     * The entry resolver that provides cached entry resolution.
     * Translators use this to resolve child entries during tree rewriting.
     */
    protected final EntryResolver entryResolver = (entry, c) -> {
        // computeIfAbsent is unsuitable because this may be invoked recursively
        final AnyColdEntry cached = entryMapping.get(entry);
        if (cached != null) {
            (entry.isTree() ? treeCacheHits : blobCacheHits).incrementAndGet();
            return cached;
        }
        (entry.isTree() ? treeCacheMisses : blobCacheMisses).incrementAndGet();
        final AnyColdEntry result = rewriteEntry(entry, c);
        entryMapping.put(entry, result);
        return result;
    };

    /**
     * Rewrites an entry by dispatching to the appropriate type.
     */
    protected AnyColdEntry rewriteEntry(final Entry entry, final Context c) {
        final Context uc = c.with(Key.entry, entry);
        final AnyColdEntry result = switch (entry.getType()) {
            case blob -> rewriteBlobEntry(HotEntry.of(entry, source), uc).fold(target, uc);
            case tree -> {
                final String path = entry.isRoot() ? "" : c.getPath() + "/" + entry.name;
                final String dir = isPathSensitive ? path : null;
                yield rewriteTreeEntry(HotEntry.ofTree(entry, source, dir), entryResolver, uc.with(Key.path, path));
            }
            case link -> rewriteLinkEntry(entry, uc);
        };
        log.debug("Rewrite {}: {} -> {} {}", entry.getType(), entry, result, c);
        return result;
    }

    protected AnyHotEntry rewriteBlobEntry(BlobEntry entry, Context c) {
        return entry;
    }

    /**
     * Rewrites a tree entry. Loads children from the source, rewrites each with caching,
     * and writes the resulting tree to the target.
     */
    protected AnyColdEntry rewriteTreeEntry(TreeEntry entry, EntryResolver resolver, Context c) {
        final List<Entry> entries = new ArrayList<>();
        for (final Entry e : entry.getEntries()) {
            final AnyColdEntry rewritten = resolver.resolve(e, c);
            rewritten.stream().filter(r -> !r.getId().equals(ZERO)).forEach(entries::add);
        }
        final ObjectId newId = entries.isEmpty() ? ZERO : target.writeTree(entries, c);
        if (log.isDebugEnabled() && !newId.equals(entry.getId())) {
            log.debug("Rewrite tree: {} -> {} {}", entry.getId().name(), newId.name(), c);
        }
        return newId == ZERO ? AnyColdEntry.empty() : Entry.of(entry.getMode(), entry.getName(), newId, entry.getDirectory());
    }

    protected AnyColdEntry rewriteLinkEntry(Entry entry, Context c) {
        return entry;
    }

    /**
     * Rewrites the author identity of a commit.
     */
    protected PersonIdent rewriteAuthor(final PersonIdent author, final Context c) {
        return rewritePerson(author, c);
    }

    /**
     * Rewrites the committer identity of a commit.
     */
    protected PersonIdent rewriteCommitter(final PersonIdent committer, final Context c) {
        return rewritePerson(committer, c);
    }

    /**
     * Rewrites a person identity.
     */
    protected PersonIdent rewritePerson(final PersonIdent person, final Context c) {
        return person;
    }

    /**
     * Rewrites the message of a commit.
     */
    protected String rewriteCommitMessage(final String message, final Context c) {
        return rewriteMessage(message, c);
    }

    /**
     * Rewrites a message.
     */
    protected String rewriteMessage(final String message, @SuppressWarnings("unused") final Context c) {
        return message;
    }

    /**
     * Rewrites the extra headers (those between {@code committer} and the blank line) of a
     * commit. Called only when {@code --extra-attributes} is enabled. The default returns
     * {@code headers} unchanged, which preserves the original bytes verbatim.
     */
    protected CommitHeaders rewriteExtraHeaders(final CommitHeaders headers, @SuppressWarnings("unused") final Context c) {
        return headers;
    }


    /**
     * Writes this run's rewritten refs to the target, pruning obsolete refs when
     * {@link #isAuthoritativeRefs}.
     */
    protected void updateRefs(final Context c) {
        final List<RefEntry> desired = rewriteRefs(scope, c);
        for (final RefEntry ref : desired) {
            log.debug("Update ref: {} {}", ref, c);
            target.applyRefUpdate(ref);
        }
        if (isAuthoritativeRefs) {
            final Set<String> produced = desired.stream().map(r -> r.name).collect(Collectors.toSet());
            for (final RefEntry ref : defaultScope(target)) {
                if (!produced.contains(ref.name)) {
                    log.debug("Delete obsolete ref: {} {}", ref, c);
                    target.applyRefDelete(ref);
                }
            }
        }
    }

    /**
     * Resolves a ref entry to its rewritten form, memoizing the result over
     * {@link #rewriteRefEntry}.
     */
    protected RefEntry resolveRefEntry(final RefEntry entry, final Context c) {
        final RefEntry cache = refEntryMapping.get(entry);
        if (cache != null) {
            return cache;
        } else {
            final RefEntry result = rewriteRefEntry(entry, c);
            refEntryMapping.put(entry, result);
            return result;
        }
    }

    /**
     * Maps the given source refs to the refs this run wants the target to hold, dropping any that
     * rewrite to nothing.
     */
    protected List<RefEntry> rewriteRefs(final List<RefEntry> sourceRefs, final Context c) {
        final List<RefEntry> desired = new ArrayList<>();
        for (final RefEntry ref : sourceRefs) {
            final RefEntry rewritten = resolveRefEntry(ref, c.with(Key.ref, ref));
            if (rewritten != RefEntry.EMPTY) {
                desired.add(rewritten);
            }
        }
        return desired;
    }

    /**
     * Rewrites a ref entry.
     */
    protected RefEntry rewriteRefEntry(final RefEntry entry, final Context c) {
        final String newName = rewriteRefName(entry.name, c);
        if (entry.isSymbolic()) {
            final RefEntry target = source.getRef(entry.target);
            if (target == null) {
                // A dangling target (e.g. an unborn branch) cannot be resolved; keep its name as-is.
                return RefEntry.of(newName, entry.target);
            }
            final Context uc = c.with(Key.ref, target);
            final String newTarget = resolveRefEntry(target, uc).name;
            return RefEntry.of(newName, newTarget);
        } else {
            final int type = source.getObjectType(entry.id);
            final ObjectId newObjectId = rewriteRefObject(entry.id, type, c);
            return newObjectId == ZERO ? RefEntry.EMPTY : RefEntry.of(newName, newObjectId);
        }
    }

    /**
     * Rewrites the object that a ref or tag points to, yielding the object to bind the ref/tag to.
     */
    protected ObjectId rewriteRefObject(final ObjectId id, final int type, final Context c) {
        return switch (type) {
            case Constants.OBJ_COMMIT -> {
                // A commit target binds to its rewritten image.
                final ObjectId newCommitId = commitMapping.get(id);
                if (newCommitId == null) {
                    log.warn("Rewritten commit not found: {} {}", id.name(), c);
                    yield id;
                }
                yield newCommitId;
            }
            case Constants.OBJ_TREE -> {
                // A tree reached only through the ref: delegate to rewriteRefTree, whose
                // (overridable) implementation decides how the tree maps to a target object.
                log.warn("A ref or tag points to a tree object {} (not a commit); rewriting it {}", id.name(), c);
                yield rewriteRefTree(id, c);
            }
            case Constants.OBJ_BLOB -> {
                // Likewise a blob reached only through the ref: delegate to rewriteRefBlob, whose
                // (overridable) implementation decides how the blob maps to a target object.
                log.warn("A ref or tag points to a blob object {} (not a commit); rewriting it {}", id.name(), c);
                yield rewriteRefBlob(id, c);
            }
            case Constants.OBJ_TAG -> {
                // A tag pointing to another tag: recurse so the whole chain is rewritten.
                final ObjectId newTagId = tagMapping.get(id);
                yield newTagId != null ? newTagId : rewriteTag(source.parseTag(id), c);
            }
            default -> {
                log.warn("Ignore unknown type ({}): {} {}", type, id.name(), c);
                yield id;
            }
        };
    }

    /**
     * Rewrites a tree that a ref or tag points to directly (one not reached through any commit).
     */
    protected ObjectId rewriteRefTree(final ObjectId id, final Context c) {
        return resolveRootTree(id, c);
    }

    /**
     * Rewrites a blob that a ref or tag points to directly (one not contained in any tree).
     */
    protected ObjectId rewriteRefBlob(final ObjectId id, final Context c) {
        // Present the blob as a single regular-file entry at the repository root, named after the
        // ref, so it goes through the same blob rewriting as tree contents (giving it a path context).
        final RefEntry ref = c.getRef();
        final String name = ref != null ? Repository.shortenRefName(ref.name) : "";
        final Entry entry = Entry.of(FileMode.REGULAR_FILE.getBits(), name, id, isPathSensitive ? "" : null);
        // Project the rewritten entry (or entries) back onto the single-object ref target.
        final List<Entry> rewritten = entryResolver.resolve(entry, c).stream().toList();
        return switch (rewritten.size()) {
            case 0 -> ZERO;                        // emptied out: delete the ref
            case 1 -> rewritten.get(0).getId();    // one object: a content change, or a blob-to-tree promotion
            default -> {
                // Several entries: wrap them in a tree and bind the ref to it, preserving the
                // transformation's full output (the ref target's type changes from blob to tree).
                yield target.writeTree(rewritten, c);
            }
        };
    }

    /**
     * Rewrites a tag object.
     */
    protected ObjectId rewriteTag(final RevTag tag, final Context c) {
        final Context uc = c.with(Key.rev, tag, Key.tag, tag);
        final ObjectId oldId = tag.getId();

        final ObjectId oldObjectId = tag.getObject().getId();
        final int type = source.getObjectType(oldObjectId);
        final ObjectId newObjectId = rewriteRefObject(oldObjectId, type, uc);
        if (newObjectId == ZERO) {
            log.debug("Delete tag {} due to its object to be deleted {}", oldId, c);
            return ZERO;
        }
        log.debug("Rewrite tag object: {} -> {} {}", oldObjectId.name(), newObjectId.name(), c);

        final String tagName = tag.getTagName();
        final PersonIdent origTagger = tag.getTaggerIdent();
        final String origMessage = tag.getFullMessage();
        final PersonIdent tagger = rewriteTagger(origTagger, tag, uc);
        final String message = rewriteTagMessage(origMessage, uc);
        final ObjectId newId;
        if (config.isRewritingExtraAttributes) {
            // Preserve original bytes for unchanged fields so a legacy-encoded tagger or message
            // survives byte-for-byte; re-serialize only when the rewriter changed the value.
            final byte[] taggerBytes;
            if (tagger == null) {
                taggerBytes = null;
            } else if (tagger.equals(origTagger)) {
                taggerBytes = RawGitObjectCodec.rawTagger(tag);
            } else {
                taggerBytes = tagger.toExternalString().getBytes(StandardCharsets.UTF_8);
            }
            final byte[] messageBytes = message.equals(origMessage)
                    ? RawGitObjectCodec.rawTagMessage(tag)
                    : message.getBytes(StandardCharsets.UTF_8);
            // Preserve any bytes between the tagger line and the blank line. Empty for every
            // conformant tag (and every tag we have observed); carried only so the byte-for-byte
            // invariant holds unconditionally. See extractTagHeaders.
            final byte[] extraHeaders = RawGitObjectCodec.extractTagHeaders(tag);
            newId = target.writeTag(newObjectId, type, tagName, taggerBytes, extraHeaders, messageBytes, uc);
        } else {
            newId = target.writeTag(newObjectId, type, tagName, tagger, message, uc);
        }
        log.debug("Rewrite tag: {} -> {} {}", oldId.name(), newId.name(), c);

        tagMapping.put(oldId, newId);
        return newId;
    }

    /**
     * Rewrites the tagger identity of a tag.
     */
    protected PersonIdent rewriteTagger(final PersonIdent tagger, @SuppressWarnings("unused") final RevTag tag, final Context c) {
        return rewritePerson(tagger, c);
    }

    /**
     * Rewrites the message of a tag.
     */
    protected String rewriteTagMessage(final String message, final Context c) {
        return rewriteMessage(message, c);
    }

    /**
     * Rewrites a ref name.
     */
    protected String rewriteRefName(final String name, final Context c) {
        if (name.startsWith(Constants.R_HEADS)) {
            final String branchName = name.substring(Constants.R_HEADS.length());
            return Constants.R_HEADS + rewriteBranchName(branchName, c);
        } else if (name.startsWith(Constants.R_TAGS)) {
            final String tagName = name.substring(Constants.R_TAGS.length());
            return Constants.R_TAGS + rewriteTagName(tagName, c);
        } else {
            return name;
        }
    }

    /**
     * Rewrites a local branch name.
     */
    protected String rewriteBranchName(final String name, final Context c) {
        return name;
    }

    /**
     * Rewrites a tag name.
     */
    protected String rewriteTagName(final String name, final Context c) {
        return name;
    }

    /**
     * A hook method for cleaning up.
     */
    protected void cleanUp(@SuppressWarnings("unused") final Context c) {}

    @Override
    public RepositoryRewriter toRewriter() {
        return this;
    }

    @Override
    public String toString() {
        return getClass().getName();
    }

}
