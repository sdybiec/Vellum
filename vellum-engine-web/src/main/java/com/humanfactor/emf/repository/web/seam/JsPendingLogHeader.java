package com.humanfactor.emf.repository.web.seam;

import jsinterop.annotations.JsOverlay;
import jsinterop.annotations.JsPackage;
import jsinterop.annotations.JsType;

/**
 * The JS-object shape of a pending-log header (`{ projectId, baseVersion, commitToken, mergedFrom? }`), matching the
 * {@code PendingLogHeader} the {@code vellum-client-web} store reads and writes. A plain native object bag: fields are
 * nullable strings ({@code baseVersion} / {@code commitToken} may be null).
 *
 * <p>Scaffold: the plain-{@code Object} native mapping is the conventional JsInterop form for a structural JS record;
 * confirm on the first transpile.
 */
@JsType(isNative = true, namespace = JsPackage.GLOBAL, name = "Object")
public final class JsPendingLogHeader {
  public String projectId;
  public String baseVersion;
  public String commitToken;
  /** Set only while a merge of another branch waits to be committed; otherwise absent. */
  public String mergedFrom;

  @JsOverlay
  public static JsPendingLogHeader of(String projectId, String baseVersion, String commitToken) {
    JsPendingLogHeader header = new JsPendingLogHeader();
    header.projectId = projectId;
    header.baseVersion = baseVersion;
    header.commitToken = commitToken;
    return header;
  }
}
