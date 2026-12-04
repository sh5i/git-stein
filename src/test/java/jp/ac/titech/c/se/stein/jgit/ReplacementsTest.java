package jp.ac.titech.c.se.stein.jgit;

import jp.ac.titech.c.se.stein.Application;
import jp.ac.titech.c.se.stein.app.Identity;
import jp.ac.titech.c.se.stein.core.Context;
import jp.ac.titech.c.se.stein.core.RefEntry;
import jp.ac.titech.c.se.stein.core.RepositoryAccess;
import jp.ac.titech.c.se.stein.entry.Entry;
import jp.ac.titech.c.se.stein.rewriter.RepositoryRewriter;
import jp.ac.titech.c.se.stein.testing.TestRepo;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.notes.Note;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ReplacementsTest {
    static RepositoryAccess source, replaced, unreplaced;

    static ObjectId d;

    @BeforeAll
    static void setUp() throws IOException {
        // a <- b <- c <- d on refs/heads/main, where c is replaced by a commit with no parents,
        // d by a commit with another message and tree, and the blob of c by another blob;
        // a <- e <- f <- g on refs/heads/side, where e is grafted to have no parents, and g is
        // replaced by a commit whose parent f is overridden by grafting g onto e
        source = TestRepo.create(true);
        try (final ObjectInserter inserter = source.repo.newObjectInserter()) {
            final Context c = Context.init().with(Context.Key.inserter, inserter);
            final PersonIdent who = new PersonIdent("T", "t@example.com", 0, 0);

            final ObjectId a = source.writeCommit(RepositoryAccess.NO_PARENTS, tree("a", c), who, who, "a", c);
            final ObjectId b = source.writeCommit(new ObjectId[]{a}, tree("b", c), who, who, "b", c);
            final ObjectId cc = source.writeCommit(new ObjectId[]{b}, tree("c", c), who, who, "c", c);
            d = source.writeCommit(new ObjectId[]{cc}, tree("d", c), who, who, "d", c);
            final ObjectId grafted = source.writeCommit(RepositoryAccess.NO_PARENTS, tree("c", c), who, who, "c", c);
            final ObjectId x = source.writeCommit(new ObjectId[]{cc}, tree("x", c), who, who, "x", c);
            final ObjectId blobC = source.writeBlob("c".getBytes(), c);
            final ObjectId blobZ = source.writeBlob("z".getBytes(), c);
            final ObjectId e = source.writeCommit(new ObjectId[]{a}, tree("e", c), who, who, "e", c);
            final ObjectId f = source.writeCommit(new ObjectId[]{e}, tree("f", c), who, who, "f", c);
            final ObjectId g = source.writeCommit(new ObjectId[]{f}, tree("g", c), who, who, "g", c);
            final ObjectId y = source.writeCommit(new ObjectId[]{f}, tree("y", c), who, who, "y", c);
            inserter.flush();
            source.applyRefUpdate(RefEntry.of("refs/heads/main", d));
            source.applyRefUpdate(RefEntry.of("refs/heads/side", g));
            source.applyRefUpdate(RefEntry.of("HEAD", "refs/heads/main"));
            source.applyRefUpdate(RefEntry.of(Replacements.R_REPLACE + cc.name(), grafted));
            source.applyRefUpdate(RefEntry.of(Replacements.R_REPLACE + d.name(), x));
            source.applyRefUpdate(RefEntry.of(Replacements.R_REPLACE + blobC.name(), blobZ));
            source.applyRefUpdate(RefEntry.of(Replacements.R_REPLACE + g.name(), y));
            final Path grafts = source.repo.getDirectory().toPath().resolve(Replacements.GRAFTS);
            Files.createDirectories(grafts.getParent());
            Files.writeString(grafts, "# grafts\n" + e.name() + "\n" + g.name() + " " + e.name() + "\n");
        }
        replaced = rewrite(true);
        unreplaced = rewrite(false);
    }

    private static ObjectId tree(final String content, final Context c) {
        return source.writeTree(List.of(Entry.ofBlob("f.txt", source.writeBlob(content.getBytes(), c))), c);
    }

    private static RepositoryAccess rewrite(final boolean isReplacingObjects) {
        final RepositoryAccess target = TestRepo.create(true);
        final RepositoryRewriter rewriter = new Identity().toRewriter();
        rewriter.setConfig(new Application.Config());
        rewriter.initialize(source.repo, target.repo);
        rewriter.getSource().setReplacingObjects(isReplacingObjects);
        rewriter.useDefaultScope();
        rewriter.rewrite(Context.init());
        return target;
    }

    private static List<String> messages(final List<RevCommit> commits) {
        return commits.stream().map(RevCommit::getFullMessage).toList();
    }

    private static String content(final RepositoryAccess ra, final RevCommit commit) {
        return new String(ra.readBlob(ra.lookup(commit.getTree().getId(), "f.txt")));
    }

    @AfterAll
    static void tearDown() {
        replaced.close();
        unreplaced.close();
        source.close();
    }

    @Test
    public void testReplacementsAreHonored() {
        final List<RevCommit> commits = replaced.collectCommits("refs/heads/main");
        assertEquals(List.of("c", "x"), messages(commits));
        assertEquals(0, commits.get(0).getParentCount());
        assertEquals(List.of(commits.get(0)), List.of(commits.get(1).getParents()));
        assertEquals("z", content(replaced, commits.get(0)));
        assertEquals("x", content(replaced, commits.get(1)));
    }

    @Test
    public void testGraftsOverrideReplacements() {
        final List<RevCommit> commits = replaced.collectCommits("refs/heads/side");
        assertEquals(List.of("e", "y"), messages(commits));
        assertEquals(0, commits.get(0).getParentCount());
        assertEquals(List.of(commits.get(0)), List.of(commits.get(1).getParents()));
    }

    @Test
    public void testNothingIsReplacedByDefault() {
        final List<RevCommit> commits = unreplaced.collectCommits("refs/heads/main");
        assertEquals(List.of("a", "b", "c", "d"), messages(commits));
        assertEquals("c", content(unreplaced, commits.get(2)));
        assertEquals(source.getRef("refs/heads/main").id, unreplaced.getRef("refs/heads/main").id);
    }

    @Test
    public void testNoteNamesTheReplacedCommit() throws IOException {
        final Note note = replaced.getDefaultNotes().getNote(replaced.getHead("refs/heads/main"));
        assertEquals(d.name(), new String(replaced.readBlob(note.getData())));
    }

    @Test
    public void testReplaceRefsAreNotCarriedOver() {
        assertTrue(replaced.getRefs().stream().noneMatch(r -> r.name.startsWith(Replacements.R_REPLACE)));
    }

    @Test
    public void testFewReplacements() throws IOException {
        // grafts alone, then a single replace ref: the fewest that a chain lookup must handle
        try (final RepositoryAccess ra = TestRepo.create(true)) {
            final ObjectId a, b;
            try (final ObjectInserter inserter = ra.repo.newObjectInserter()) {
                final Context c = Context.init().with(Context.Key.inserter, inserter);
                final PersonIdent who = new PersonIdent("T", "t@example.com", 0, 0);
                final ObjectId tree = ra.writeTree(List.of(Entry.ofBlob("f.txt", ra.writeBlob("a".getBytes(), c))), c);
                a = ra.writeCommit(RepositoryAccess.NO_PARENTS, tree, who, who, "a", c);
                b = ra.writeCommit(new ObjectId[]{a}, tree, who, who, "b", c);
                inserter.flush();
            }
            final Path grafts = ra.repo.getDirectory().toPath().resolve(Replacements.GRAFTS);
            Files.createDirectories(grafts.getParent());
            Files.writeString(grafts, b.name() + "\n");

            final Replacements graftsOnly = Replacements.read(ra.repo);
            assertEquals(a, graftsOnly.resolve(a));
            try (final RevWalk walk = new RevWalk(graftsOnly.wrap(ra.repo.newObjectReader()))) {
                assertEquals(0, walk.parseCommit(b).getParentCount());
            }

            ra.applyRefUpdate(RefEntry.of(Replacements.R_REPLACE + a.name(), b));
            assertEquals(b, Replacements.read(ra.repo).resolve(a));
        }
    }
}
