package com.humanfactor.emf.repository.server;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.VersionSummaries;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The browser client commits and shares without a time, for the server to record its own (ADR 0015); a client that
 * sends one keeps it.
 */
class AVersionSentWithoutATimeGetsTheServersTest {

    private static final String P = "proj";
    private static final Instant NOW = Instant.parse("2026-12-22T09:30:00.123Z");
    private static final Instant CLIENTS = Instant.parse("2026-12-20T08:00:00Z");
    private final ModelElementId e = ModelElementId.fromString("e");

    private VersioningEngine engine;

    @BeforeEach
    void setUp() {
        // The nanoseconds beyond a millisecond are dropped, so every store keeps the same time.
        engine = new VersioningEngine(new InMemoryPersistenceProvider(), 5)
                .withClock(Clock.fixed(NOW.plusNanos(456_789), ZoneOffset.UTC));
    }

    private InMemoryProject initial() {
        InMemoryProject project = new InMemoryProject();
        project.addElement(ModelElement.create(e, "Book"));
        return project;
    }

    private ChangePackage retitle(String from, String to, LogMessage log) {
        return new ChangePackage(List.of(new AttributeOperation(e, "title", from, to)), log);
    }

    private static Instant timeOf(Version version) {
        return version.changePackage().logMessage().timestamp();
    }

    @Test
    void aShareACommitAndAReBaselineWithoutATimeGetTheServers() {
        LogMessage none = new LogMessage("ana", null, "browser");
        Version root = engine.share(P, initial(), none);
        Version commit = engine.commit(P, retitle(null, "Emma", none), none);
        Version rebased = engine.reBaseline(P, Branch.DEFAULT, initial(), none);

        assertEquals(NOW, timeOf(root));
        assertEquals(NOW, timeOf(commit));
        assertEquals(NOW, timeOf(rebased));
        assertEquals(new LogMessage("ana", NOW, "browser"), commit.changePackage().logMessage());
        assertEquals(1, commit.changePackage().size());
        assertEquals(List.of(NOW, NOW, NOW), VersionSummaries.from(engine.history(P, Branch.DEFAULT), Map.of())
                .stream().map(VersionSummary::time).toList());
    }

    @Test
    void aTimeTheClientSentIsKept() {
        LogMessage sent = new LogMessage("scott", CLIENTS, "desktop");
        assertEquals(CLIENTS, timeOf(engine.share(P, initial(), sent)));
        ChangePackage changes = retitle(null, "Emma", sent);
        assertEquals(changes, engine.commit(P, changes, sent).changePackage());
    }

    @Test
    void aVersionWithNoLogMessageStillHasNone() {
        assertNull(engine.share(P, initial(), null).changePackage().logMessage());
    }
}
