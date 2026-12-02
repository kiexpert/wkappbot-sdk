// Narrow metadata extraction for CI-assisted owner portal navigation.
// Raw accessibility trees can contain messages, passwords or account details;
// only generic navigation labels are returned. Do not log raw MCP responses.
const NAVIGATION = /^(?:chatgpt|chrome|firefox|browser|openai|plugins?|apps?|upload(?: plugin)?|upload new or existing plugin|new plugin|create plugin|with mcp|dashboard|developer|settings|sign in|log in|log out|continue|mcp|menu|create|search|connect|account|publish|submit|review|verify|details|more|next|close|open|google|microsoft|home|all apps|my apps|manage|project|organization|profile|add|back|cancel|select|choose|browse|choose file|file|add new|plugin directory|plugin creator|sign up|start|tools|authentication|developer mode)$/i;
const SAFE_PHRASE = /\b(?:upload new or existing plugin|plugin directory|with mcp|connect mcp server|developer identity|verify domain|submit for review|create plugin|upload plugin|plugin details|plugin review|all apps|your apps|openai platform|openai developers|developer dashboard|apps management)\b/i;
function safeLabel(raw) {
  if (typeof raw !== "string") return "";
  const s = raw.trim().replace(/\s+/g, " ");
  if (!s || s.length > 90 || /[@<>]|\b(?:token|password|secret|api key|session|cookie|billing|credit card|\d{6,})\b/i.test(s)) return "";
  return NAVIGATION.test(s) || SAFE_PHRASE.test(s) ? s.slice(0,90) : "";
}
export function summarizePortalTree(jsonText) {
  if (typeof jsonText !== "string" || jsonText.length > 500000)
    return {ok:false,reason:"invalid_tree_size"};
  let root;
  try { root = JSON.parse(jsonText); } catch {return {ok:false,reason:"invalid_tree_json"};}
  if (!root || typeof root !== "object" || Array.isArray(root))
    return {ok:false,reason:"invalid_tree_type"};
  const stack=[root], labels=[], unique=new Set();
  let nodes=0;
  while (stack.length && nodes < 1500) {
    const n=stack.pop();nodes++;
    if (!n || typeof n !== "object" || Array.isArray(n)) continue;
    for (const field of ["text","desc"]) {
      const label=safeLabel(n[field]);
      if (label && !unique.has(label.toLowerCase()) && labels.length < 45) {
        unique.add(label.toLowerCase());
        labels.push({label,clickable:n.clickable===true,editable:n.editable===true});
      }
    }
    if (Array.isArray(n.children)) for(let i=n.children.length-1;i>=0;i--)stack.push(n.children[i]);
  }
  const klass=typeof root.class==="string" ? root.class.slice(0,90).replace(/[^\w.$]/g,"") : "";
  return {ok:true,rootClass:klass,nodes,labels};
}
