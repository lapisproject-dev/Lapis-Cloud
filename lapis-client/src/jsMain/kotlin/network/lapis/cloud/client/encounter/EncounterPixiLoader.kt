package network.lapis.cloud.client.encounter

import kotlin.js.Promise

/**
 * V1.9.360 -- the ONE place where Pixi.js is loaded. A `fun interface` so that a test can hand the canvas renderer a fake scene (a real
 * dynamic chunk does not exist under Karma).
 */
internal fun interface EncounterPixiLoader {
    /** A scene that is not initialised yet ([EncounterPixiScene.init] makes the WebGL renderer). Rejects when the chunk cannot be had. */
    fun load(): Promise<EncounterPixiScene>
}

/**
 * Production: a dynamic `import()`, which Webpack cuts into a chunk of its own, fetched from the SAME origin the page came from and only
 * when somebody opens the graphic map (`verifyPixiLazyChunk` in `build.gradle.kts` checks on the production bundle that the main bundle holds no
 * Pixi). The polyfill `pixi.js/unsafe-eval` comes FIRST and in the same chain: it swaps the shader and uniform code generators that would use
 * `new Function(...)` for versions without it, so a page whose Content-Security-Policy forbids `'unsafe-eval'` still works.
 */
internal val productionPixiLoader =
    EncounterPixiLoader {
        importPixi().then<EncounterPixiScene> { module -> PixiJsScene(module) }
    }

/**
 * V1.9.368 -- with the ESM build, `import('pixi.js')` does not run Pixi's side-effect registration modules. Under tree-shaking and
 * `sideEffects: false` they are dropped, so `renderer.renderPipes` lacks `graphics`, `mesh`, `text` and `tilingSprite`. Graphics and Text then
 * draw nothing (0 drawElements, only `clear`) and the map stays empty. `pixi.js/graphics` and `pixi.js/text` register those pipes; they must be
 * imported explicitly, after `unsafe-eval` and before the main import. With `require('pixi.js')` (CommonJS) the pipes are present, which is why
 * the old `require`-based smoke test was blind to this. No accessibility, events or filters modules are added on purpose (privacy).
 */
private fun importPixi(): Promise<dynamic> =
    js(
        "import('pixi.js/unsafe-eval')" +
            ".then(function () { return Promise.all([import('pixi.js/graphics'), import('pixi.js/text')]); })" +
            ".then(function () { return import('pixi.js'); })",
    )
