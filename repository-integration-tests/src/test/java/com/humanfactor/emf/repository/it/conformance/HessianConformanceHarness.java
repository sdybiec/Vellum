package com.humanfactor.emf.repository.it.conformance;

import com.humanfactor.emf.repository.security.AclAuthorizationStrategy;
import com.humanfactor.emf.repository.security.Credentials;
import com.humanfactor.emf.repository.security.InMemoryAuthenticationStrategy;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.security.SessionManager;
import com.humanfactor.emf.repository.server.RepositoryService;
import com.humanfactor.emf.repository.server.SecuredRepositoryService;
import com.humanfactor.emf.repository.server.SessionScopedRepository;
import com.humanfactor.emf.repository.server.VersioningEngine;
import com.humanfactor.emf.repository.server.persistence.InMemoryPersistenceProvider;
import com.humanfactor.emf.repository.transport.EmbeddedServerPolicy;
import com.humanfactor.emf.repository.transport.hessian.client.VellumHessianClient;
import com.humanfactor.emf.repository.transport.hessian.server.JettyHessianServer;

import java.net.URI;

/**
 * A guarded Hessian port and a client authenticated against it, for the conformance subclasses to build on.
 *
 * <p>Deliberately assembled the same way as the HTTP conformance tests' fixture — the same
 * {@code SecuredRepositoryService} over the same in-memory provider, one user, one session — so that when a
 * contract passes on one transport and fails on the other, the difference is the transport and not the setup.
 * The only asymmetry is where the session comes from: there is no JSON port here, so it is minted directly from
 * the {@link SessionManager} rather than through {@code login}.
 */
final class HessianConformanceHarness implements AutoCloseable {

    static final String USER = "alice";
    static final String PASSWORD = "pw";

    private final JettyHessianServer server;
    private final SecuredRepositoryService secured;
    private final VersioningEngine engine;
    private final SessionId session;
    private final VellumHessianClient client;

    HessianConformanceHarness() {
        InMemoryAuthenticationStrategy users = new InMemoryAuthenticationStrategy().addUser(USER, PASSWORD);
        SessionManager sessions = new SessionManager(users);
        this.engine = new VersioningEngine(new InMemoryPersistenceProvider());
        this.secured = new SecuredRepositoryService(
                new RepositoryService(engine), sessions, new AclAuthorizationStrategy());
        this.server = new JettyHessianServer(
                SessionScopedRepository.resolver(secured), EmbeddedServerPolicy.none(), 0).start();
        this.session = sessions.login(new Credentials(USER, PASSWORD)).id();
        this.client = new VellumHessianClient(URI.create("http://localhost:" + server.port()))
                .useSession(session.value());
    }

    /** The client under test — every contract call goes over the wire through this. */
    VellumHessianClient client() {
        return client;
    }

    /** The session id, for the contracts whose gateway signatures carry one. */
    SessionId session() {
        return session;
    }

    /** The guarded service, for seeding fixtures without going through the wire under test. */
    SecuredRepositoryService secured() {
        return secured;
    }

    /** The engine behind the service, for server-side operations no client can start, such as a migration. */
    VersioningEngine engine() {
        return engine;
    }

    @Override
    public void close() {
        server.stop();
    }
}
