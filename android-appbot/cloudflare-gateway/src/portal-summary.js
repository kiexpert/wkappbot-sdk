// Narrow metadata extraction for CI-assisted owner portal navigation.
// Raw accessibility trees can contain messages, passwords or account details;
// only generic navigation labels are returned. Do not log raw MCP responses.
const NAVIGATION = /^(?:chatgpt|chrome|firefox|browser|openai|plugins?|apps?|upload(?: plugin)?|upload new or existing plugin|new plugin|create plugin|with mcp|dashboard|developer|settings|sign in|log in|log out|continue|mcp|menu|create|search|connect|account|publish|submit|review|verify|details|more|next|close|open|google|microsoft|home|all apps|my apps|manage|project|organization|profile|add|back|cancel|select|choose|browse|choose file|file|add new|plugin directory|plugin creator|sign up|start|tools|authentication|developer mode)$/i;
const SAFE_PHRASE = /\b(?:upload new or existing plugin|plugin directory|with mcp|connect mcp server|developer identity|verify domain|submit for review|create plugin|upload plugin|plugin details|plugin review|all apps|your apps|openai platform|openai developers|developer dashboard|apps management)\b/i;
function safeLabel(raw) {
  if (typeof raw !== "string") return "";
  const s = raw.trim().replace(/\s+/g, " ");
  if (!s || s.length > 90 || /[@<>]|\b(?:token|password|secret|api key|session|cookie|billing|credit card|\d{6,})\b/i.test(s)) return "";
  return (NAVIGATION.test(s) || (SAFE_PHRASE.exec(s)?.[0]?.toLowerCase() === s.toLowerCase())) ? s : "";
}
function safeControlLabel(raw) {
  // Clickable content can still be private chat text. Expose only exact
  // navigation labels; never infer safety from character set or length.
  return safeLabel(raw);
}
export function summarizePortalTree(jsonText) {
  if (typeof jsonText !== "string" || jsonText.length > 500000)
    return {ok:false,reason:"invalid_tree_size"};
  let root;
  try { root = JSON.parse(jsonText); } catch {return {ok:false,reason:"invalid_tree_json"};}
  if (!root || typeof root !== "object" || Array.isArray(root))
    return {ok:false,reason:"invalid_tree_type"};
  const stack=[{node:root,depth:0}], labels=[], controls=[], packages=new Set(), unique=new Set();
  let maxDepthSeen=0, webViewNodes=0, textNodes=0, truncatedNodes=0;
  let nodes=0;
  while (stack.length && nodes < 1500) {
    const {node:n,depth}=stack.pop();nodes++;
    maxDepthSeen=Math.max(maxDepthSeen,depth);
    if (!n || typeof n !== "object" || Array.isArray(n)) continue;
    const klass=typeof n.class==="string" ? n.class : "";
    if (/WebView|WebContent|Document|BrowserFrame/i.test(klass)) webViewNodes++;
    if (typeof n.text==="string" && n.text.trim()) textNodes++;
    if (n.truncated===true) truncatedNodes++;
    const viewId=typeof n.id==="string" ? n.id : "";
    const pkg=viewId.match(/^([A-Za-z][A-Za-z0-9_.]+):id\//)?.[1];
    if (pkg && packages.size < 6) packages.add(pkg);
    if ((n.clickable===true || n.editable===true) && controls.length < 50) {
      const name=safeControlLabel(n.desc) || safeControlLabel(n.text);
      const id=viewId.match(/:id\/([A-Za-z0-9_]+)$/)?.[1] || "";
      if (name || id) controls.push({
        label:name,resource:id,
        clickable:n.clickable===true,editable:n.editable===true
      });
    }
    for (const field of ["text","desc"]) {
      const label=safeLabel(n[field]);
      if (label && !unique.has(label.toLowerCase()) && labels.length < 45) {
        unique.add(label.toLowerCase());
        labels.push({label,clickable:n.clickable===true,editable:n.editable===true});
      }
    }
    if (Array.isArray(n.children)) for(let i=n.children.length-1;i>=0;i--)stack.push({node:n.children[i],depth:depth+1});
  }
  const klass=typeof root.class==="string" ? root.class.slice(0,90).replace(/[^\w.$]/g,"") : "";
  return {ok:true,rootClass:klass,nodes,maxDepthSeen,webViewNodes,textNodes,truncatedNodes,treeTruncated:root.treeTruncated===true,packages:[...packages],labels,controls};
}

// Do not send a URL to an arbitrary editable control (including page inputs).
// Only the verified Chromium address-bar resource is currently supported here.
export function portalAddressTarget(text) {
  if (typeof text !== "string" || text.length > 500000) return null;
  let root;
  try { root = JSON.parse(text); } catch { return null; }
  const packageName = "com.android.chrome";
  const windowId = root?.windowId;
  if (root?.packageName !== packageName || !Number.isSafeInteger(windowId) || windowId < 0) return null;
  const target = packageName + ":id/url_bar";
  const stack = [root];
  let found = false, visited = 0;
  while (stack.length) {
    const n = stack.pop();
    if (!n || typeof n !== "object" || n.truncated || ++visited > 2000) return null;
    if (n.id === target && n.packageName === packageName && n.windowId === windowId && n.editable === true) {
      if (found) return null;
      found = true;
    }
    if (Array.isArray(n.children)) for (const c of n.children) stack.push(c);
  }
  return found ? { target, packageName, windowId } : null;
}
