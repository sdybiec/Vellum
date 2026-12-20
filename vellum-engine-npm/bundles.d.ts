/** The bundles a published package carries, under fixed names. */
export declare const PACKAGED_BUNDLE_DIR: string;
/** This package's own bundles when installed from the registry, else the Maven build output in the Vellum repository. */
export declare function bundleDir(): string;
/** The three bundle files of `dir`, as absolute paths in load order; throws unless there is exactly one per role. */
export declare function engineBundles(dir?: string): [string, string, string];
