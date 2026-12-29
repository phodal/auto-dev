"use strict";

// Keep extension entry import on Node's native loader so registerHooks can run.
exports.importModule = specifier => import(specifier);
