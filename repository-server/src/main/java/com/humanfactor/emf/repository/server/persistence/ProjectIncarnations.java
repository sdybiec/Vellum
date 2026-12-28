package com.humanfactor.emf.repository.server.persistence;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Which project each id stood for when this node last looked, so that what the node remembers under an id is dropped when
 * another project has it.
 *
 * <p>A project's id can be used again after the project is deleted, and its version ids then start at {@code v0} again. The
 * node that deletes a project forgets it. No other node of a fleet is told, so each one asks: see
 * {@link PersistenceProvider#incarnationOf}.
 */
public final class ProjectIncarnations {

    private final Map<String, String> known = new ConcurrentHashMap<>();

    /** What {@link #ask} last found for the id; null if there was no such project, or nothing has asked. */
    public String known(String projectId) {
        return known.get(projectId);
    }

    /**
     * Compares the store's answer with the last one, and runs {@code forget} if it is another.
     *
     * <p>The store is asked a second time before anything changes, under the monitor. Without that a thread that asked before
     * a deletion and got here late would put the old answer back over the new one.
     */
    public void check(String projectId, Supplier<String> ask, Runnable forget) {
        if (Objects.equals(ask.get(), known.get(projectId))) {
            return;
        }
        synchronized (this) {
            String now = ask.get();
            if (Objects.equals(now, known.get(projectId))) {
                return;
            }
            forget.run();
            if (now == null) {
                known.remove(projectId);
            } else {
                known.put(projectId, now);
            }
        }
    }

    /**
     * Runs {@code remember} unless the id has changed hands since {@code before} was {@link #known}: a read that began on the
     * old project and ends after {@link #check} dropped it must not bring it back.
     */
    public synchronized void unlessChanged(String projectId, String before, Runnable remember) {
        if (Objects.equals(before, known.get(projectId))) {
            remember.run();
        }
    }
}
