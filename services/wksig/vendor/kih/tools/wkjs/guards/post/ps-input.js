'use strict';
// JS twins of the payload readers in tools/wkharness-common-utils.ps1 that the ps1 post hook calls:
//   Get-wkharnessInputObject (lines 93-102), Get-wkharnessInputValue (lines 104-130), Get-wkharnessCommandText (lines 132-139).
// PowerShell finds a property by name case-insensitively (PSObject.Properties[$Name]), so prop() does the same: an exact
// key wins, else the first key that matches ignoring case. A value counts when it is not null and its [string] is not ''.
// [string] of an array joins the items with a space, which psString() reproduces for the command-text cast.

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

// PSObject.Properties[$Name]: the value of the property named name, ignoring case; undefined when the object has none.
function prop(obj, name) {
  wkLap('ps-input: prop');
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return undefined;
  if (Object.prototype.hasOwnProperty.call(obj, name)) return obj[name];
  const low = String(name).toLowerCase();
  const k = Object.keys(obj).find((x) => x.toLowerCase() === low);
  return k === undefined ? undefined : obj[k];
}

// [string]$v: null is '', an array joins its items with a space, anything else is String().
function psString(v) {
  wkLap('ps-input: psString');
  if (v === null || v === undefined) return '';
  if (Array.isArray(v)) return v.map(psString).join(' ');
  return String(v);
}

function present(v) {
  wkLap('ps-input: present');
  return v !== null && v !== undefined && psString(v) !== '';
}

// PowerShell truthiness for a JSON value: '' 0 false null and an empty array are false.
function psTruthy(v) {
  wkLap('ps-input: psTruthy');
  if (v === null || v === undefined || v === false || v === '' || v === 0) return false;
  if (Array.isArray(v)) return v.length > 0 && (v.length > 1 || psTruthy(v[0]));
  return true;
}

// Get-wkharnessInputObject: tool_input, else input, else arguments, the first that is truthy. Claude post line 66 also
// copies input onto tool_input when tool_input is absent, which this order already gives.
function inputObject(entry) {
  wkLap('ps-input: inputObject');
  if (!entry || typeof entry !== 'object') return null;
  for (const n of ['tool_input', 'input', 'arguments']) {
    const v = prop(entry, n);
    if (psTruthy(v)) return v;
  }
  return null;
}

// Get-wkharnessInputValue: the input object's value, then the top-level value, then for file_path and path the five
// alternate names, each read from the input object first and the top level second. Returns the raw value or null.
function inputValue(entry, name) {
  wkLap('ps-input: inputValue');
  try {
    if (!entry || typeof entry !== 'object') return null;
    const obj = inputObject(entry);
    let v = prop(obj, name);
    if (present(v)) return v;
    v = prop(entry, name);
    if (present(v)) return v;
    if (name === 'file_path' || name === 'path') {
      for (const alt of ['AbsolutePath', 'TargetFile', 'path', 'absolute_path', 'file_path']) {
        v = prop(obj, alt);
        if (present(v)) return v;
        v = prop(entry, alt);
        if (present(v)) return v;
      }
    }
  } catch (_) { /* the ps1 catch returns $null */ }
  return null;
}

// Get-wkharnessCommandText: the first truthy of CommandLine, command, prompt, content, file_path, cast to [string].
function commandText(entry) {
  wkLap('ps-input: commandText');
  for (const n of ['CommandLine', 'command', 'prompt', 'content', 'file_path']) {
    const v = inputValue(entry, n);
    if (psTruthy(v)) return psString(v);
  }
  return '';
}

module.exports = { prop, psString, psTruthy, inputObject, inputValue, commandText };
