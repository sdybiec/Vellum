package com.humanfactor.emf.repository.it.conformance;

import com.humanfactor.emf.repository.clientkit.acl.AclGateway;
import com.humanfactor.emf.repository.clientkit.history.HistoryEntry;
import com.humanfactor.emf.repository.clientkit.history.HistoryGateway;
import com.humanfactor.emf.repository.clientkit.repo.RemoteProject;
import com.humanfactor.emf.repository.clientkit.repo.RemoteProjectDetails;
import com.humanfactor.emf.repository.clientkit.repo.RepositoryGateway;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.security.Role;
import com.humanfactor.emf.repository.security.SessionId;
import com.humanfactor.emf.repository.transport.VersionSummary;
import com.humanfactor.emf.repository.transport.hessian.client.VellumHessianClient;
import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.VersionId;

import java.util.List;
import java.util.Map;

/**
 * Clientkit gateway adapters over the Hessian transport, so the kit's transport-neutral conformance contracts can
 * be run against the binary wire as they are against JSON.
 *
 * <h2>Why these live in test scope</h2>
 * The contracts are the point; a production {@code HessianRepositoryGateway} is not, yet. Nothing in the kit asks
 * for one, and putting it in {@code repository-clientkit} is not even possible: {@code ModuleBoundaryTest}'s
 * {@code nothingDependsOnTheHessianBindingExceptThroughTheSpi} rule forbids any production class outside
 * {@code ..transport.hessian..} from referencing the binding, which is exactly the acyclicity ADR 0001 exists to
 * protect. Test scope in the integration module is where cross-tier wiring belongs, and it keeps the conformance
 * claim honest: these prove the <em>transport</em> satisfies the contracts, not that the SDK ships a Hessian
 * gateway.
 *
 * <p>Each adapter is deliberately thin. Anything it had to compute rather than delegate would be logic the JSON
 * gateway does not have, and the two would then be satisfying the contract by different means — which is the one
 * way a conformance suite can pass while proving nothing about parity.
 */
final class HessianGateways {

    private HessianGateways() {
    }

    /** {@link RepositoryGateway} over the Hessian project-management route. */
    static RepositoryGateway repository(VellumHessianClient vellum) {
        return new RepositoryGateway() {
            @Override
            public List<RemoteProject> listProjects(SessionId ignored) {
                // The session is carried by the client, not passed per call: the transport authenticates the
                // connection. The contract's SessionId argument is the JSON gateway's shape and is unused here.
                return vellum.projects().listProjects().stream()
                        .map(id -> new RemoteProject(id, vellum.sync().headOf(id, Branch.DEFAULT)))
                        .toList();
            }

            @Override
            public List<String> branches(SessionId ignored, String projectId) {
                return vellum.projects().branches(projectId).stream().map(Branch::name).toList();
            }

            /**
             * Mirrors {@code HttpRepositoryGateway.details} call for call, including its best-effort catches:
             * the contract asserts on the head, branches and the ADR 0014 content type, and a details view that
             * assembled them differently would satisfy the contract without demonstrating parity.
             */
            @Override
            public RemoteProjectDetails details(SessionId ignored, String projectId) {
                VersionId head = vellum.sync().headOf(projectId, Branch.DEFAULT);
                String author = "";
                String message = "";
                try {
                    for (VersionSummary version : vellum.projects().history(projectId, Branch.DEFAULT)) {
                        if (version.id().equals(head)) {
                            author = version.author();
                            message = version.message();
                            break;
                        }
                    }
                } catch (RuntimeException historyUnavailable) {
                    // leave author/message blank — the head id and branches are still worth showing
                }
                Map<String, Role> grants;
                try {
                    grants = vellum.projects().listGrants(projectId);
                } catch (RuntimeException notPermitted) {
                    grants = Map.of(); // a non-administrator may not read the ACL
                }
                String metamodelId = null;
                try {
                    metamodelId = vellum.metamodels().metamodelOf(projectId);
                } catch (RuntimeException unavailable) {
                    // best-effort, exactly as for a legacy project
                }
                String contentType = null;
                try {
                    contentType = vellum.metamodels().contentTypeOf(projectId);
                } catch (RuntimeException unavailable) {
                    // best-effort
                }
                return new RemoteProjectDetails(projectId, head, author, message,
                        branches(ignored, projectId), grants, metamodelId, contentType);
            }

            @Override
            public Role roleOf(SessionId ignored, String projectId, String principal) {
                try {
                    return vellum.projects().listGrants(projectId).get(principal);
                } catch (RuntimeException notPermitted) {
                    return null; // ACL unreadable by this caller → role unknown
                }
            }

            @Override
            public void deleteProject(SessionId ignored, String projectId, String confirmation) {
                vellum.projects().deleteProject(projectId, confirmation);
            }

            @Override
            public void uploadMetamodel(SessionId ignored, String projectId, byte[] ecore) {
                vellum.metamodels().uploadMetamodel(projectId, ecore);
            }

            @Override
            public byte[] downloadMetamodel(SessionId ignored, String projectId) {
                return vellum.metamodels().downloadMetamodel(projectId);
            }

            @Override
            public String publishMetamodel(SessionId ignored, String nsUri, byte[] ecore) {
                return vellum.metamodels().putCatalogMetamodel(nsUri, ecore);
            }

            @Override
            public byte[] fetchCatalogMetamodel(SessionId ignored, String nsUri) {
                return vellum.metamodels().catalogMetamodel(nsUri);
            }

            /*
             * These two used to keep the interface's throwing defaults, on the recorded ground that "history
             * bundles are bulk byte transfer and are not on this port, which the contract's optional-capability
             * shape already allows". Both halves had stopped being true. The port serves exportHistory and
             * importHistory — Hessian is in fact the better wire for a byte[], which travels as native chunked
             * binary rather than base64 — and the contract had no optional-capability shape: it did not mention
             * these members at all, so the permission the comment claimed was granted by nothing.
             */
            @Override
            public byte[] exportHistory(SessionId ignored, String projectId) {
                return vellum.projects().exportHistory(projectId);
            }

            @Override
            public void importHistory(SessionId ignored, String projectId, byte[] bundle) {
                vellum.projects().importHistory(projectId, bundle);
            }
        };
    }

    /** {@link AclGateway} over the Hessian project-management route. */
    static AclGateway acl(VellumHessianClient vellum) {
        return new AclGateway() {
            @Override
            public Map<String, Role> listGrants(String projectId) {
                return vellum.projects().listGrants(projectId);
            }

            @Override
            public void grantRole(String projectId, String username, Role role) {
                vellum.projects().grantRole(projectId, username, role);
            }

            @Override
            public void revokeRole(String projectId, String username) {
                vellum.projects().revokeRole(projectId, username);
            }
        };
    }

    /** {@link HistoryGateway} over the Hessian routes — listing from management, changes from sync. */
    static HistoryGateway history(VellumHessianClient vellum) {
        return new HistoryGateway() {
            @Override
            public List<HistoryEntry> history(String projectId, String branch) {
                return vellum.projects().history(projectId, branch).stream()
                        .map(HessianGateways::toEntry).toList();
            }

            @Override
            public List<String> branches(String projectId) {
                return vellum.projects().branches(projectId).stream().map(Branch::name).toList();
            }

            @Override
            public VersionId headOf(String projectId, String branch) {
                return vellum.sync().headOf(projectId, branch);
            }

            @Override
            public List<AbstractOperation> changesBetween(String projectId, VersionId from, VersionId to) {
                return vellum.sync().getChanges(projectId, from, to);
            }

            @Override
            public void tag(String projectId, VersionId version, String name) {
                vellum.projects().tag(projectId, version, name);
            }

            @Override
            public boolean removeTag(String projectId, String name) {
                return vellum.projects().removeTag(projectId, name);
            }

            @Override
            public Map<String, VersionId> tags(String projectId) {
                return vellum.projects().tags(projectId);
            }
        };
    }

    /** The same field-for-field mapping {@code HttpHistoryGateway} performs, from the same DTO. */
    private static HistoryEntry toEntry(VersionSummary v) {
        return new HistoryEntry(v.id(), v.branch(), v.author(), v.message(),
                v.operations(), v.hasSnapshot(), v.previous(), v.mergedFrom(), v.tags(), v.time(),
                v.metamodel(), v.committedBy());
    }
}
