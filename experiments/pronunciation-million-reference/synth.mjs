import {pathToFileURL} from 'node:url';
import fs from 'node:fs';
const [modulePath,manifestPath]=process.argv.slice(2);
const ESpeakNg=(await import(pathToFileURL(modulePath))).default;
for(const row of JSON.parse(fs.readFileSync(manifestPath,'utf8'))){
 try{
  const instance=await ESpeakNg({preRun:[m=>m.FS.writeFile('/input.txt',new TextEncoder().encode(row.text))],arguments:['-v',row.voice,'-b','1','-s',String(row.speed),'-p',String(row.pitch),'-w','/output.wav','-f','/input.txt']});
  const raw=instance.FS.readFile('/output.wav');if(raw.length<1000||raw.length>1000000)throw Error('size');
  console.log(JSON.stringify({id:row.id,wav:Buffer.from(raw).toString('base64')}));
 }catch{
  console.log(JSON.stringify({id:row.id,error:'synthesis_failed'}));
 }
}
