package com.humanfactor.emf.repository.api.backup;

import java.util.List;

/**
 * What a store restore did (PROD-05). Part of the client↔server contract — the operator client reconstructs it
 * from a restore response — so it lives in {@code api.backup} beside {@link IntegrityReport}.
 *
 * @param shreddedTenants tenants the archive carried a crypto-shred tombstone for, kept deleted on the restored node
 * @param archiveCarriedAcl whether the archive carried project ACL grants at all. {@code false} for an archive
 *                          written before backups carried them, or by a node with no ACL store wired: the target's
 *                          grants were then left exactly as they were, which {@link #notes} says in words
 * @param aclGrantsRestored how many {@code (project, user) → role} grants were written into the target's ACL
 * @param notes             operator-facing statements about the restore that are not failures
 */
public record RestoreReport(List<String> shreddedTenants, boolean archiveCarriedAcl, int aclGrantsRestored,
                            List<String> notes) {

    public RestoreReport {
        shreddedTenants = shreddedTenants == null ? List.of() : List.copyOf(shreddedTenants);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }
}
