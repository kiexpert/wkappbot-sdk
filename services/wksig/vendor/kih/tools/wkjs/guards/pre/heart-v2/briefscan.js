'use strict';
// tools/wkjs/guards/pre/heart-v2/briefscan.js -- port of wkharness-guards-briefscan.ps1 (Split-WkCommandFromBriefText).
// A delegation launcher's quoted or here-document BRIEF is DATA: the knowledge and singlewrite checkers scan only the
// Invocation. The self-test block at the bottom of the .ps1 runs only when the file is executed, not dot-sourced.
const { wkLap } = require('../../../contract');
const { rx, isNullOrEmpty } = require('./ps');

const LAUNCHER = rx(String.raw`^\s*(?:Agent\.cmd|Agent\.ps1|wkcodex(?:\.sh|\.cmd|\.ps1)?|wkclaude|wkgpt|wkopus|wksonnet|wkhaiku|wkgroq|wkcerbras|wkgemini|wkagy|agy|codex|wkhippo)\b`);
// Here-doc opener + body + matching closer at the end of the string. (?s) makes the body span lines.
// Case-sensitive on purpose: the PS pattern carries no (?i), so the \2 closer must match its opener exactly.
const HEREDOC = new RegExp(String.raw`(<<-?\s*'?([\w\u0080-￿]+)'?)\r?\n([\s\S]*?)\r?\n\s*\2\s*$`);

// Split-WkCommandFromBriefText -> { invocation, briefBody }
function splitCommandFromBriefText(command) {
  wkLap('heart-v2: splitCommandFromBriefText');
  const result = { invocation: '', briefBody: '' };
  if (isNullOrEmpty(command)) return result;
  if (!LAUNCHER.test(command)) {
    result.invocation = command;
    return result;
  }
  try {
    const hm = HEREDOC.exec(command);
    if (hm) {
      const openerEnd = hm.index + hm[1].length;
      result.invocation = command.slice(0, openerEnd);
      result.briefBody = hm[3];
      return result;
    }
    let firstQuoteIndex = -1;
    let quoteChar = '';
    for (let i = 0; i < command.length; i++) {
      const c = command[i];
      if (c === "'" || c === '"') {
        firstQuoteIndex = i;
        quoteChar = c;
        break;
      }
    }
    if (firstQuoteIndex >= 0) {
      const lastQuoteIndex = command.lastIndexOf(quoteChar);
      if (lastQuoteIndex > firstQuoteIndex) {
        result.invocation = command.slice(0, firstQuoteIndex + 1);
        const bodyStart = firstQuoteIndex + 1;
        const bodyLen = lastQuoteIndex - bodyStart;
        result.briefBody = bodyLen > 0 ? command.substr(bodyStart, bodyLen) : '';
        return result;
      }
    }
    result.invocation = command;
    result.briefBody = '';
    return result;
  } catch (e) {
    return { invocation: '', briefBody: '' };
  }
}

// _H2_GetBriefScanTarget: the Invocation when there is one, else the command itself.
function briefScanTarget(cmd) {
  wkLap('heart-v2: briefScanTarget');
  const parts = splitCommandFromBriefText(cmd);
  if (parts && !isNullOrEmpty(parts.invocation)) return parts.invocation;
  return cmd;
}

module.exports = { splitCommandFromBriefText, briefScanTarget, LAUNCHER };
