import { existsSync, readFileSync } from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import { runInThisContext } from "node:vm";

import ts from "typescript";

const require = createRequire(import.meta.url);
const root = path.resolve(import.meta.dirname, "../src");
// Compile the real server modules in memory, substituting only I/O boundaries.
export function load(relative, mocks = {}, cache = new Map()) {
  const base = path.resolve(root, relative);
  const file = existsSync(base + ".tsx") ? base + ".tsx" : base + ".ts";
  if (cache.has(file)) return cache.get(file).exports;
  const loaded = { exports: {} };
  cache.set(file, loaded);
  const code = ts.transpileModule(readFileSync(file, "utf8"), { fileName: file, compilerOptions: { jsx: ts.JsxEmit.ReactJSX, module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const localRequire = id => {
    if (id in mocks) return mocks[id];
    if (id.startsWith("@/")) return load(id.slice(2), mocks, cache);
    if (id.startsWith(".")) return load(path.relative(root, path.resolve(path.dirname(file), id)), mocks, cache);
    return require(id);
  };
  runInThisContext(`(function(require,module,exports){${code}\n})`, { filename: file })(localRequire, loaded, loaded.exports);
  return loaded.exports;
}
