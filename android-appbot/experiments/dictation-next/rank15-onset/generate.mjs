if (process.argv[2] !== '--run') { console.log('Usage: run.sh --benchmark'); process.exit(process.argv.length === 2 ? 0 : 2); }
// Fix the test process wall clock for deterministic synthetic breath noise.
Date.now = () => 1700000000000;
const {default: ESpeakNg} = await import(process.env.ONSET_ESPEAK_MODULE);
const phrases=['\ubb38\uc774 \uc5f4\ub9bd\ub2c8\ub2e4','\ubb38\uc774 \ub2eb\ud799\ub2c8\ub2e4','\ucd9c\uc785\ubb38\uc774 \ub2eb\ud799\ub2c8\ub2e4','\uc62c\ub77c\uac11\ub2c8\ub2e4','\ub0b4\ub824\uac11\ub2c8\ub2e4','\uc9c0\ud558 \uc774 \uce35\uc785\ub2c8\ub2e4','\ud68c\uc758\ub97c \uc2dc\uc791\ud569\ub2c8\ub2e4','\ud68c\uc758\ub97c \ub9c8\uce69\ub2c8\ub2e4','\uc11c\ubc84\ub97c \uc2dc\uc791\ud569\ub2c8\ub2e4','\uc11c\ubc84\ub97c \uc885\ub8cc\ud569\ub2c8\ub2e4','\uc815\ub958\uc7a5\uc5d0 \ub3c4\ucc29\ud569\ub2c8\ub2e4','\ubc84\uc2a4\uac00 \ucd9c\ubc1c\ud569\ub2c8\ub2e4','\ubc30\ud3ec\ub97c \uc2dc\uc791\ud569\ub2c8\ub2e4','\ubc30\ud3ec\ub97c \ub9c8\uce69\ub2c8\ub2e4','\uc18c\ub9ac\uac00 \uc791\uc2b5\ub2c8\ub2e4','\uc18c\ub9ac\uac00 \ud07d\ub2c8\ub2e4','\uc7a5\uc560\ub97c \ud655\uc778\ud569\ub2c8\ub2e4','\uc7a5\uc560\ub97c \ubcf5\uad6c\ud569\ub2c8\ub2e4','\uc9c0\ub2a5 \ud3ec\ud138\uc785\ub2c8\ub2e4','\ud074\ub77c\uc6b0\ub4dc \uac1c\ubc1c\uc785\ub2c8\ub2e4','\uc74c\uc131 \uc778\uc2dd\uc785\ub2c8\ub2e4','\uc74c\uc131 \uc870\ud569\uc785\ub2c8\ub2e4','\uae30\uc220 \ud68c\uc758\uc785\ub2c8\ub2e4','\ub2e4\uc74c \uc5ed\uc785\ub2c8\ub2e4'];
for(let i=0;i<phrases.length;i++) for(const [mode,voice,speed,pitch] of [['bank','ko','155','50'],['independent','ko','170','65'],['pseudo_whisper','ko+whisper','155','50']]) {
 const instance=await ESpeakNg({preRun:[m=>m.FS.writeFile('/input.txt',new TextEncoder().encode(phrases[i]))],arguments:['-v',voice,'-b','1','-s',speed,'-p',pitch,'-w','/output.wav','-f','/input.txt']});
 const raw=instance.FS.readFile('/output.wav');
 if(raw.length<1000)throw Error('empty');
 console.log(JSON.stringify({i,phrase:phrases[i],mode,wav:Buffer.from(raw).toString('base64')}));
}
