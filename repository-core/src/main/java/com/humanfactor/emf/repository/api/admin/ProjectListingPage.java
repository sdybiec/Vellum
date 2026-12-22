package com.humanfactor.emf.repository.api.admin;

import java.util.List;

/**
 * One page of the operator's project listing, in project-id order. {@code next} is the cursor for the following
 * page — the last project id on this one, passed back as {@code after} — and null when this page is the last.
 * Paging is by id rather than offset so that a project shared or deleted between two pages neither repeats nor
 * skips one that was there throughout.
 */
public record ProjectListingPage(List<ProjectListing> projects, String next) {

    public ProjectListingPage {
        projects = projects == null ? List.of() : List.copyOf(projects);
    }
}
