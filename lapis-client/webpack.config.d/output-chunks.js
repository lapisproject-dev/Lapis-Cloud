// V1.9.394: lazy chunks carry their content hash in the file name and live under chunks/. After a deploy, an old tab (or an
// old cached bundle) then asks for a name that no longer exists and gets a clean 404, never new code mixed with old.
// Production only: the dev server and Karma stay as they are. The server side is ClientBundleRoutes.kt, the build guard is
// verifyClientChunkLayout. main.bundle.js keeps its name.
if (config.mode === "production") {
    config.output = config.output || {};
    config.output.chunkFilename = "chunks/[id].[contenthash:20].js";
}
