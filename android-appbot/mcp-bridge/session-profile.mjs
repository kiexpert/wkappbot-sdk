// Opt-in, local POSIX profile. Identity survives forever; it is never authorization.
import { constants, lstatSync, fstatSync, mkdirSync, openSync, closeSync, readSync, writeFileSync, renameSync, unlinkSync, fsyncSync } from "node:fs";
import { resolve, dirname, join, parse } from "node:path";
import { createHash, randomBytes } from "node:crypto";
const sha = s => createHash("sha256").update(s).digest("hex");
const hex = /^[0-9a-f]{64}$/;
const sid = /^[0-9a-f]{32}$/;
const LIMIT = 256 * 1024;
const same = (a,b) => a.dev === b.dev && a.ino === b.ino;
const absent = Symbol("missing");

function privateStat(st, directory, uid) {
  if ((directory ? !st.isDirectory() : !st.isFile()) || (st.mode & 0o077) ||
      st.uid !== uid || (!directory && st.nlink !== 1)) throw new Error("profile must be private");
}
// No symlink ancestors or directories replaceable by another UID. A sticky
// root/owner-controlled directory (e.g. /tmp) protects existing owned children.
function ancestors(path, uid) {
  const chain = [];
  for (let p = path;; p = dirname(p)) { chain.push(p); if (p === parse(p).root) break; }
  for (const p of chain.reverse()) {
    const st = lstatSync(p);
    if (!st.isDirectory() || (st.uid !== uid && st.uid !== 0) ||
        ((st.mode & 0o022) && !(st.mode & 0o1000))) throw new Error("unsafe profile ancestor");
  }
}
function existing(path, uid) {
  try { const st=lstatSync(path); privateStat(st,false,uid); return st; }
  catch(e) { if(e.code==="ENOENT")return null;throw e; }
}
function readPrivate(path, uid, guard) {
  guard();
  const expected = existing(path,uid); if(!expected)return absent;
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const actual=fstatSync(fd);privateStat(actual,false,uid);
    if(!same(expected,actual)||actual.size>LIMIT)throw new Error("profile changed or too large");
    const buf=Buffer.alloc(LIMIT+1);let n=0;
    while(n<buf.length){const k=readSync(fd,buf,n,buf.length-n,null);if(!k)break;n+=k;}
    if(n>LIMIT||!same(actual,fstatSync(fd)))throw new Error("profile changed or too large");
    guard();
    return JSON.parse(buf.subarray(0,n).toString("utf8"));
  }finally{closeSync(fd);}
}
function atomicWrite(path, value, uid, guard, syncDir) {
  guard(); existing(path,uid);
  const raw=JSON.stringify(value);
  if(Buffer.byteLength(raw)>LIMIT)throw new Error("profile file too large");
  const temp=path+"."+randomBytes(12).toString("hex");
  let fd,created;
  try{
    fd=openSync(temp,constants.O_WRONLY|constants.O_CREAT|constants.O_EXCL|constants.O_NOFOLLOW,0o600);
    created=fstatSync(fd);privateStat(created,false,uid);
    writeFileSync(fd,raw);fsyncSync(fd);closeSync(fd);fd=undefined;
    guard();if(!same(created,lstatSync(temp)))throw new Error("profile temp replaced");
    renameSync(temp,path);syncDir();
  }finally{
    if(fd!==undefined)closeSync(fd);
    try{guard();if(created&&same(created,lstatSync(temp)))unlinkSync(temp);}catch{}
  }
}
export function openSessionProfile(input) {
  if(process.platform==="win32"||typeof process.getuid!=="function"||
     !Number.isInteger(constants.O_NOFOLLOW)||!Number.isInteger(constants.O_DIRECTORY))
    throw new Error("session profiles require POSIX private-file guarantees");
  const uid=process.getuid(),dir=resolve(input);
  ancestors(dirname(dir),uid);
  try{mkdirSync(dir,{mode:0o700});}catch(e){if(e.code!=="EEXIST")throw e;}
  const expected=lstatSync(dir);privateStat(expected,true,uid);
  const dirFd=openSync(dir,constants.O_RDONLY|constants.O_DIRECTORY|constants.O_NOFOLLOW);
  let dirClosed=false;
  const closeDir=()=>{if(!dirClosed){dirClosed=true;closeSync(dirFd);}};
  try{
    const actual=fstatSync(dirFd);privateStat(actual,true,uid);
    if(!same(expected,actual))throw new Error("profile directory changed");
    const guard=()=>{ancestors(dirname(dir),uid);const check=lstatSync(dir);privateStat(check,true,uid);if(!same(actual,check))throw new Error("profile directory replaced");};
    const syncDir=()=>{guard();fsyncSync(dirFd);};
    const lock=join(dir,"active.lock");guard();
    // No time-based takeover. A second process cannot use the profile lease.
    const lockFd=openSync(lock,constants.O_WRONLY|constants.O_CREAT|constants.O_EXCL|constants.O_NOFOLLOW,0o600);
    const locked=fstatSync(lockFd);privateStat(locked,false,uid);
    let closed=false;
    function close(){
      if(closed)return;closed=true;
      try{guard();if(same(locked,lstatSync(lock))){unlinkSync(lock);syncDir();}}catch{}
      finally{closeSync(lockFd);closeDir();}
    }
    try{
      fsyncSync(lockFd);syncDir();
      const idFile=join(dir,"identity.json"),leaseFile=join(dir,"lease.json");
      let record=readPrivate(idFile,uid,guard);
      if(record===absent){
        // An orphan lease is not a newly enrolled identity. Fail closed.
        if(existing(leaseFile,uid))throw new Error("profile identity missing");
        record={version:1,id:randomBytes(32).toString("hex")};atomicWrite(idFile,record,uid,guard,syncDir);
      }
      if(record?.version!==1||!hex.test(record.id||""))throw new Error("invalid profile identity");
      const key=(base,bearer,params)=>sha(JSON.stringify(["appbot-native-profile-lease-v1",record.id,base,sha(bearer),params]));
      const requireOpen=()=>{if(closed)throw new Error("profile closed");guard();if(!same(locked,lstatSync(lock)))throw new Error("profile lock replaced");};
      const clear=()=>{requireOpen();if(existing(leaseFile,uid)){unlinkSync(leaseFile);syncDir();}};
      return Object.freeze({
        id:record.id,close,clear,
        load(base,bearer,params){
          requireOpen();const row=readPrivate(leaseFile,uid,guard);
          if(row===absent)return null;
          if(row?.version!==1||row.key!==key(base,bearer,params)||!sid.test(row.sid||"")||
             !row.result||typeof row.result!=="object"||Array.isArray(row.result)||
             typeof row.result.protocolVersion!=="string"){clear();return null;}
          return {sid:row.sid,result:row.result};
        },
        save(base,bearer,params,id,result){
          requireOpen();
          // Don't persist an upstream response that reflects the credential.
          if(sid.test(id||"")&&result&&typeof result.protocolVersion==="string"&&
             !JSON.stringify(result).includes(bearer))
            atomicWrite(leaseFile,{version:1,key:key(base,bearer,params),sid:id,result},uid,guard,syncDir);
          else clear();
        },
      });
    }catch(e){close();throw e;}
  }catch(e){try{closeDir();}catch{}throw e;}
}
