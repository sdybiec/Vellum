package com.humanfactor.emf.repository.clientkit.emf.workspace;

import com.humanfactor.emf.repository.client.ChangeRecorder;
import com.humanfactor.emf.repository.client.ProjectSpace;
import com.humanfactor.emf.repository.operation.AbstractOperation;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The recorders over one project's several models, as the one recorder the sync verbs suspend and count. */
final class SeveralRecorders implements ChangeRecorder {

    private final Set<ChangeRecorder> recorders = new LinkedHashSet<>();
    private Supplier<ProjectSpace> projectSpace; // null until installed
    private Consumer<AbstractOperation> dropped;
    private int depth;
    private long droppedByRemoved;

    void add(ChangeRecorder recorder) {
        recorders.add(recorder);
        recorder.onDropped(dropped);
        for (int i = 0; i < depth; i++) {
            recorder.suspend();
        }
        if (projectSpace != null) {
            recorder.install(projectSpace);
        }
    }

    void remove(ChangeRecorder recorder) {
        if (recorders.remove(recorder)) {
            recorder.uninstall();
            droppedByRemoved += recorder.droppedWhileSuspended();
        }
    }

    @Override
    public void install(Supplier<ProjectSpace> projectSpace) {
        this.projectSpace = projectSpace;
        recorders.forEach(recorder -> recorder.install(projectSpace));
    }

    @Override
    public void uninstall() {
        recorders.forEach(ChangeRecorder::uninstall);
        projectSpace = null;
    }

    @Override
    public void beginComposite() {
        projectSpace.get().beginComposite();
    }

    @Override
    public void endComposite() {
        projectSpace.get().endComposite();
    }

    @Override
    public void suspend() {
        depth++;
        recorders.forEach(ChangeRecorder::suspend);
    }

    @Override
    public void resume() {
        if (depth > 0) {
            depth--;
            recorders.forEach(ChangeRecorder::resume);
        }
    }

    @Override
    public boolean isSuspended() {
        return depth > 0;
    }

    @Override
    public long droppedWhileSuspended() {
        return droppedByRemoved + recorders.stream().mapToLong(ChangeRecorder::droppedWhileSuspended).sum();
    }

    @Override
    public void onDropped(Consumer<AbstractOperation> sink) {
        this.dropped = sink;
        recorders.forEach(recorder -> recorder.onDropped(sink));
    }
}
