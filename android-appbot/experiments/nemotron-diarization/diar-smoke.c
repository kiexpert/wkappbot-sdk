/* Local integration proof for NVIDIA NeMo-Speech.cpp v0.3.1's public C ABI.
 * Only parses the exact pinned NVIDIA AMI fixture (16k mono PCM16 WAV). */
#define _POSIX_C_SOURCE 200809L
#include <nemo_speech/diar.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <math.h>
#include <string.h>
#include <time.h>

static unsigned u16(const unsigned char *p) { return p[0] | ((unsigned)p[1] << 8); }
static uint32_t u32(const unsigned char *p) { return u16(p) | ((uint32_t)u16(p+2)<<16); }
static double now(void) { struct timespec t; if (clock_gettime(CLOCK_MONOTONIC,&t)) return -1; return t.tv_sec+t.tv_nsec*1e-9; }
static int ok(nemo_speech_asr_status s, const char *stage) {
    if (s == NEMO_SPEECH_ASR_OK) return 1;
    fprintf(stderr,"%s status=%d\n",stage,(int)s); return 0;
}
int main(int argc, char **argv) {
    enum { RATE=16000, SAMPLES=960000, CHUNK=3200, MAX_FRAMES=7000 };
    if (argc != 3) { fprintf(stderr,"usage: diar-smoke MODEL_PIN WAV_PIN\n"); return 2; }
    FILE *input=fopen(argv[2],"rb"); if (!input) return 3;
    unsigned char hdr[44];
    if (fread(hdr,1,sizeof hdr,input)!=sizeof hdr || memcmp(hdr,"RIFF",4) || u32(hdr+4)!=SAMPLES*2+36 ||
        memcmp(hdr+8,"WAVEfmt ",8) || u32(hdr+16)!=16 || u16(hdr+20)!=1 || u16(hdr+22)!=1 ||
        u32(hdr+24)!=RATE || u32(hdr+28)!=RATE*2 || u16(hdr+32)!=2 || u16(hdr+34)!=16 ||
        memcmp(hdr+36,"data",4) || u32(hdr+40)!=SAMPLES*2) { fclose(input); return 4; }
    int rc=5; nemo_speech_diar_model *model=NULL; nemo_speech_diar_stream *stream=NULL;
    float *prob=NULL; nemo_speech_diar_segment *segments=NULL;
    nemo_speech_diar_model_config cfg={0}; cfg.size=sizeof cfg; cfg.model_path=argv[1]; cfg.gpu=-1; cfg.left_context_frames=-1;
    const char *version=nemo_speech_asr_version(); if (!version || strcmp(version,"nemo-speech-asr 0.3.1")) goto done;
    double load_start=now(); if (load_start<0 || !ok(nemo_speech_diar_create(&cfg,&model),"create") || !model) goto done;
    double start=now(); if (start<load_start) goto done;
    int speakers=nemo_speech_diar_num_speakers(model); double cadence=nemo_speech_diar_seconds_per_frame(model);
    if (speakers!=8 || !isfinite(cadence) || fabs(cadence-.01)>1e-9) goto done;
    if (!ok(nemo_speech_diar_stream_open(model,&stream),"open") || !stream) goto done;
    for (size_t done_n=0;done_n<SAMPLES;done_n+=CHUNK) {
        unsigned char bytes[CHUNK*2]; float pcm[CHUNK];
        if (fread(bytes,1,sizeof bytes,input)!=sizeof bytes) goto done;
        for (size_t i=0;i<CHUNK;i++) { unsigned v=u16(bytes+2*i); pcm[i]=(float)(v>=32768?(int)v-65536:(int)v)/32768.f; }
        if (!ok(nemo_speech_diar_stream_push_f32(stream,pcm,CHUNK,RATE),"push")) goto done;
    }
    if (fgetc(input)!=EOF || ferror(input)) goto done;
    if (!ok(nemo_speech_diar_stream_finish(stream),"finish")) goto done;
    double elapsed=now()-start; if (!isfinite(elapsed) || elapsed<0) goto done;
    int64_t frames=nemo_speech_diar_frame_count(stream);
    if (frames<5400 || frames>MAX_FRAMES || nemo_speech_diar_frame_probs_start(stream)!=0) goto done;
    size_t count=(size_t)frames*(size_t)speakers; prob=calloc(count,sizeof *prob); if (!prob) goto done;
    if (!ok(nemo_speech_diar_frame_probs(stream,prob,count),"frame-probs")) goto done;
    double sum=0; float maxp=0; for(size_t i=0;i<count;i++){float p=prob[i];if(!isfinite(p)||p<0||p>1)goto done;sum+=p;if(p>maxp)maxp=p;}
    size_t n=0; if (maxp<=0 || !ok(nemo_speech_diar_segments(stream,NULL,NULL,0,&n),"segment-count") || n==0 || n>count) goto done;
    segments=calloc(n,sizeof *segments); if (!segments) goto done;
    if (!ok(nemo_speech_diar_segments(stream,NULL,segments,n,&n),"segments")) goto done;
    unsigned labelmask=0; for(size_t i=0;i<n;i++){nemo_speech_diar_segment q=segments[i];if(!isfinite(q.start_time)||!isfinite(q.end_time)||q.start_time<0||q.end_time<=q.start_time||q.end_time>61||q.speaker<1||q.speaker>speakers)goto done; labelmask|=1u<<(q.speaker-1);}
    printf("DIAR_SMOKE_PASS version=%s speaker_slots=%d cadence_s=%.3f audio_s=60.0 frames=%lld segments=%zu anonymous_label_mask=%u max_prob=%.6f mean_prob=%.6f model_load_s=%.3f inference_s=%.3f\n",version,speakers,cadence,(long long)frames,n,labelmask,maxp,sum/(double)count,start-load_start,elapsed);
    rc=0;
done:
    if (rc) fprintf(stderr,"DIAR_SMOKE_FAIL (validate stage/status; no device claim)\n");
    free(segments);free(prob);if(stream)nemo_speech_diar_stream_close(stream);if(model)nemo_speech_diar_destroy(model);fclose(input);return rc;
}
