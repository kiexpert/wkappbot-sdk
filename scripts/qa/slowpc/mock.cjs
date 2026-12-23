const http=require("http"),fs=require("fs");
const CMD='echo "S=$0 V=$BASH_VERSION"; echo "홍 길동" | wc -l; false || echo or-ok; pwd | wc -c; ls | head -n 2';
http.createServer((q,r)=>{let b="";q.on("data",d=>b+=d);q.on("end",()=>{
  if(!/\/v1\/messages/.test(q.url)||/count_tokens/.test(q.url)){r.writeHead(200,{"content-type":"application/json"});return r.end(/count_tokens/.test(q.url)?'{"input_tokens":10}':"{}");}
  let j={};try{j=JSON.parse(b)}catch{}
  const last=JSON.stringify((j.messages||[]).slice(-1));const hasBash=(j.tools||[]).some(t=>t.name==="Bash");const done=/tool_result/.test(JSON.stringify(j.messages||[]));
  if(done)fs.appendFileSync(process.argv[2],last.slice(0,3000)+"\n");
  const use=hasBash&&!done;const block=use?{type:"tool_use",id:"toolu_1",name:"Bash",input:{}}:{type:"text",text:""};
  const delta=use?{type:"input_json_delta",partial_json:JSON.stringify({command:CMD,description:"probe"})}:{type:"text_delta",text:"done"};
  const msg={id:"msg_1",type:"message",role:"assistant",model:j.model||"m",content:[],stop_reason:null,stop_sequence:null,usage:{input_tokens:1,output_tokens:1}};
  if(!j.stream){r.writeHead(200,{"content-type":"application/json"});return r.end(JSON.stringify({...msg,content:[use?{...block,input:{command:CMD,description:"probe"}}:{type:"text",text:"done"}],stop_reason:use?"tool_use":"end_turn"}));}
  r.writeHead(200,{"content-type":"text/event-stream"});const e=(t,d)=>r.write("event: "+t+"\ndata: "+JSON.stringify({type:t,...d})+"\n\n");
  e("message_start",{message:msg});e("content_block_start",{index:0,content_block:block});e("content_block_delta",{index:0,delta});e("content_block_stop",{index:0});
  e("message_delta",{delta:{stop_reason:use?"tool_use":"end_turn",stop_sequence:null},usage:{output_tokens:5}});e("message_stop",{});r.end();});}).listen(8971,"127.0.0.1");
