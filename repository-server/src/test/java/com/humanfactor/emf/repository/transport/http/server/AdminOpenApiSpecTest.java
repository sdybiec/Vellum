package com.humanfactor.emf.repository.transport.http.server;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the admin OpenAPI spec against drift: every route the {@link AdminHttpServer} exposes must be
 * documented in {@code deploy/api/admin-openapi.yaml}, and the operator-facing status map present. The
 * expected set mirrors the server's {@code route} switch — update both together.
 */
class AdminOpenApiSpecTest {

    private static final List<String> ROUTES = List.of(
            "/login",
            "/admin/node",
            "/admin/node/drain",
            "/admin/jobs",
            "/admin/jobs/{id}/cancel",
            "/admin/tenants/{tenant}",
            "/admin/tenants/{tenant}/suspend",
            "/admin/tenants/{tenant}/resume",
            "/admin/tenants/{tenant}/delete",
            "/admin/tenants/{tenant}/hold",
            "/admin/tenants/{tenant}/release",
            "/admin/snapshots/{project}",
            "/admin/snapshots/{project}/clear",
            "/admin/quotas",
            "/admin/quotas/{quota}/{subject}",
            "/admin/quotas/{quota}/{subject}/reconcile",
            "/admin/quotas/{quota}/budget",
            "/admin/acl/{project}",
            "/admin/acl/{project}/{username}",
            "/admin/acl/{project}/{username}/grant",
            "/admin/acl/{project}/{username}/revoke",
            "/admin/config",
            "/admin/config/{key}",
            "/admin/config/{key}/reset",
            "/admin/projects",
            "/admin/audit",
            "/admin/backup",
            "/admin/backup/verify",
            "/admin/backup/restore");

    @Test
    void everyAdminRouteIsDocumented() throws Exception {
        String spec = Files.readString(com.humanfactor.emf.repository.server.TestRepoRoot.get().resolve("deploy/api/admin-openapi.yaml"));
        assertTrue(spec.startsWith("openapi: 3"), "not an OpenAPI 3 document");
        assertTrue(spec.contains("\n  /:"), "the console route (GET /) must be documented");
        for (String route : ROUTES) {
            assertTrue(spec.contains("\n  " + route + ":"),
                    "admin OpenAPI spec is missing a documented path for: " + route);
        }
    }

    @Test
    void documentsTheOperatorStatusMap() throws Exception {
        String spec = Files.readString(com.humanfactor.emf.repository.server.TestRepoRoot.get().resolve("deploy/api/admin-openapi.yaml"));
        for (String status : List.of("401", "403", "409", "400", "501")) {
            assertTrue(spec.contains("'" + status + "'") || spec.contains("\"" + status + "\""),
                    "admin OpenAPI spec does not document HTTP " + status);
        }
    }
}
