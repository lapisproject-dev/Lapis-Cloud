// V1.9.394: writes <file>.br and <file>.gz next to the large client files, so the server never compresses them per request.
// Node built-ins only. Usage: node precompress.mjs <webpack output directory>
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";

const root = process.argv[2];
if (!root) {
    console.error("usage: node precompress.mjs <bundle directory>");
    process.exit(2);
}

const MIN_BYTES = 1024;
const MAX_RATIO = 0.95;

const wanted = [
    /^main\.bundle\.js$/,
    /^chunks\/[^/]+\.js$/,
    /^assets\/mediapipe\/tasks-vision-[^/]+\/wasm\/[^/]+\.(wasm|js)$/,
    /^assets\/rnnoise-v1\/([^/]+\.wasm|rnnoise-worklet\.js)$/,
];

function walk(dir) {
    return fs.readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
        const full = path.join(dir, entry.name);
        return entry.isDirectory() ? walk(full) : [full];
    });
}

const encodings = [
    {
        suffix: ".br",
        compress: (data) =>
            zlib.brotliCompressSync(data, {
                params: {
                    [zlib.constants.BROTLI_PARAM_QUALITY]: 11,
                    [zlib.constants.BROTLI_PARAM_SIZE_HINT]: data.length,
                },
            }),
        decompress: (data) => zlib.brotliDecompressSync(data),
    },
    {
        suffix: ".gz",
        compress: (data) => zlib.gzipSync(data, { level: 9 }),
        decompress: (data) => zlib.gunzipSync(data),
    },
];

const files = walk(root)
    .map((file) => ({ file, name: path.relative(root, file).split(path.sep).join("/") }))
    .filter(({ name }) => wanted.some((pattern) => pattern.test(name)))
    .sort((a, b) => a.name.localeCompare(b.name));

if (!files.some(({ name }) => name === "main.bundle.js")) {
    console.error(`precompress: main.bundle.js not found under ${root}`);
    process.exit(1);
}

const started = Date.now();
console.log("precompress: file, raw, br, gz (bytes; - = no variant)");
for (const { file, name } of files) {
    const data = fs.readFileSync(file);
    const sizes = encodings.map(({ suffix, compress, decompress }) => {
        const target = file + suffix;
        // a variant left over from an earlier build must never survive next to new bytes
        fs.rmSync(target, { force: true });
        if (data.length < MIN_BYTES) return "-";
        const packed = compress(data);
        if (packed.length > data.length * MAX_RATIO) return "-";
        if (!decompress(packed).equals(data)) {
            console.error(`precompress: round trip mismatch for ${name}${suffix}`);
            process.exit(1);
        }
        const temporary = target + ".tmp";
        fs.writeFileSync(temporary, packed);
        fs.renameSync(temporary, target);
        return String(packed.length);
    });
    console.log(`precompress: ${name} ${data.length} ${sizes.join(" ")}`);
}
console.log(`precompress: ${files.length} files in ${Math.round((Date.now() - started) / 1000)} s`);
