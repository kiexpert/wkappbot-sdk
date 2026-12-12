import assert from "node:assert/strict";
import {summarizePortalTree, portalAddressTarget} from "../src/portal-summary.js";

function deepTree(depth, leaf) {
  let node=leaf;
  for(let i=0;i<depth;i++) node={
    class:"android.view.ViewGroup",id:"",text:"",desc:"",
    clickable:false,editable:false,children:[node]
  };
  return node;
}
const portal=deepTree(22,{
  class:"android.webkit.WebView",id:"com.microsoft.emmx:id/webcontent",
  clickable:false,editable:false,text:"",desc:"",
  children:[{
    class:"android.widget.Button",text:"Create plugin",desc:"",
    id:"",clickable:true,editable:false,children:[]
  },{
    class:"android.widget.TextView",text:"person@example.com",desc:"",
    id:"",clickable:false,editable:false,children:[]
  },{
    class:"android.widget.TextView",text:"API token 12345678",desc:"",
    id:"",clickable:false,editable:false,children:[]
  }]
});
const result=summarizePortalTree(JSON.stringify(portal));
assert.equal(result.ok,true);
assert.equal(result.maxDepthSeen,23);
assert.equal(result.webViewNodes,1);
assert(result.labels.some(l=>l.label==="Create plugin"));
assert(!JSON.stringify(result).includes("person@example.com"));
assert(!JSON.stringify(result).includes("12345678"));
assert.equal(result.packages[0],"com.microsoft.emmx");
assert.equal(result.controls[0].label,"Create plugin");
assert.equal(result.textNodes,3);
const empty=summarizePortalTree(JSON.stringify({class:"android.widget.FrameLayout",children:[]}));
assert.equal(empty.ok,true);
assert.equal(empty.webViewNodes,0);
assert.equal(empty.labels.length,0);
assert.equal(summarizePortalTree("<broken").ok,false);
assert.equal(summarizePortalTree("x".repeat(500001)).reason,"invalid_tree_size");
console.log("PASS: deep browser tree, sanitized labels and zero private content");

const scope = {packageName:"com.android.chrome", windowId:4};
const urlBar = {...scope, id:"com.android.chrome:id/url_bar", editable:true};
assert.deepEqual(portalAddressTarget(JSON.stringify({...scope, children:[urlBar]})),
  {...scope,target:urlBar.id});
for (const tree of [
  {...scope, children:[urlBar,urlBar]},
  {...scope, children:[urlBar,{truncated:true}]},
  {...scope, children:[{...urlBar,windowId:5}]},
  {...scope, packageName:"com.example.fixture", children:[urlBar]},
  {...scope, children:[{...urlBar,id:"com.android.chrome:id/page_editor"}]},
]) assert.equal(portalAddressTarget(JSON.stringify(tree)),null);
console.log("PASS: portal address targeting rejects ambiguity, truncation, page inputs and incorrect scope");
