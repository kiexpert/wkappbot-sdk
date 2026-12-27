"""Exact-source signed Guide profile and advisory quality observations (QA only)."""
import json,re,pathlib
from utterance_observation import observe as observe_utterance
LEGACY="legacy-v10"
RENDERER="renderer-34fadf2a"
DENSITY="density-da34c4316"
VAD="vad-dfe3d9e1"
R1546="stream-39af0c13"
R1593="async-multi-138a47ae"
VAD_PROFILES=(VAD,R1546,R1593)
DENSITY_PROFILES=(DENSITY,VAD,R1546,R1593)
MODERN_PROFILES=(RENDERER,DENSITY,VAD,R1546,R1593)
PACKAGE="kr.kivilab.appbot"
SIGNER="25ba015503b7de8e55a018d0756923afbf17a851aa0d461825ddb75926519f02"
# Only exact known signed artifacts; no version threshold or observed-label fallback.
LEGACY_IDENTITIES={
 ("4efc7669a100facd662f711f4dc34e2ff9cbff78",1469,"7b55a09e0bb3ed5737d2560bec5c691f084df594fe743b4d12ee8b296d127807"),
 ("e7eb98cad5b9722e9f81c0a395362d118a85d54d",1488,"513150b217cb3b6c07d47d657d8489339327e3651585dc7bb72adb2e6d0622c9"),
 ("c73a4491688985ede07d17e66379452e6499f237",1494,"140e8801c88bbbd73d23d58abbd578a40a169b75544b2da9fedd4b9b0dd23be9"),
 ("706c0754410a003a0f38f21f64987c8211ed07dd",1497,"e266987e5c99c508a1ac904bda66dc14764521c00a6e1550ba9c01c2a9307092"),
}
# Official r1499 published 2026-12-26; exact signed artifact 17911037769 from run51944621219.
# Seven UI/route/lifecycle source blobs match reviewed34fadf2a byte-for-byte.
RENDERER_IDENTITIES=frozenset({
 ("d626782a055cd13f3819127d6bcff7266d248ace",1499,"24389ee9ffa0a54f7b2ab8c7541174943e175b1efc7666dd0b0fc83d43b91d7a"),
})
# Exact official published r1503, artifact17916078641/run51958772881.
DENSITY_IDENTITIES=frozenset({
 ("da34c4316f94eda9cfa4b207e59887f11cfe439f",1503,"5691b5563e04d56ef536784efca88aea64f62d947cb6231c74a8900c3e7d995c"),
})
# Exact official r1510, signed artifact17923380644/run51975110890; audited VAD wrapper source.
VAD_IDENTITIES=frozenset({
 ("dfe3d9e1a2722b2c5f995234d9929419ca005c12",1510,"9443d8cdfc346735b6d912ee1e80ac8691d1b03fdf704103dc1309895066d056"),
})
# Exact published r1546, signed artifact17952458290/run52050472674.
R1546_IDENTITIES=frozenset({
 ("39af0c138c15fdd79ab954791a0ca27d39cafc79",1546,"fbc49edbf65ff0a0439e92e14ce9a2992f97f913fb3f417e7ffb99e92c1aa324"),
})
# Exact official r1593 release bytes + signed-build/archive identity; no version fallback.
R1593_KEY=("138a47ae5e989b9385e2d16ab342dad5e39b84d1",1593,
 "37b4b9fe919fa17e9f544862d1aef19fc935d2424d122e6039b2c83c5e02e667")
R1593_PROOF={"artifact_id":17962407964,"build_run_id":52074951100,
 "zip_sha256":"568068de1ddf5ec47e345006424bf9c064a04195f11cca498fda13016f0c42b0",
 "artifact_name":"android-appbot-release-apk","signed_job_id":161018847037}
def select_profile(proof,expected_apk=None):
 if proof.get("source_repository")!="kiexpert/wkappbot-sdk" or proof.get("expected_signer_sha256")!=SIGNER:
  raise RuntimeError("Wrong signed candidate repository/signer")
 key=(proof.get("source_commit"),proof.get("version_code"),proof.get("apk_sha256"))
 if expected_apk is not None and key[2]!=expected_apk:raise RuntimeError("Profile APK digest mismatch")
 if key in LEGACY_IDENTITIES:return LEGACY
 if key in RENDERER_IDENTITIES:return RENDERER
 if key in DENSITY_IDENTITIES:return DENSITY
 if key in VAD_IDENTITIES:return VAD
 if key in R1546_IDENTITIES:return R1546
 if key==R1593_KEY and all(proof.get(k)==v for k,v in R1593_PROOF.items()):return R1593
 raise RuntimeError("Unsupported exact signed Guide profile; audit source and artifact first")
def from_evidence(parent,expected_apk=None):
 return select_profile(json.loads((pathlib.Path(parent)/"signed-candidate-provenance.json").read_text()),expected_apk)
def tagged(nodes,tag):
 return [n for n in nodes if n.get("resource-id","").rsplit("/",1)[-1]==tag]
def phrases(nodes):
 return " ".join(n.get("text","") for n in nodes if n.get("text"))
def descendants(n):return list(n.iter("node"))
def single_label(nodes,tag):
 t=tagged(nodes,tag)
 return phrases(descendants(t[0])).strip() if len(t)==1 else None
def card_nodes(nodes):
 cards=tagged(nodes,"home_dictation_card")
 if (not nodes or len(cards)!=1 or len(tagged(nodes,"appbot_guide_tab"))!=1 or
     any(n.get("package")!=PACKAGE or "fixture_" in n.get("resource-id","") for n in nodes) or
     "고급 설정 접기" in phrases(nodes)):return []
 return descendants(cards[0])
def queue_state(nodes,profile=RENDERER):
 if profile in DENSITY_PROFILES:
  parts=density_parts(nodes)
  return {"정상":NORMAL,"처리 중":BEHIND,"입력 누락":LOST}.get(parts[-1]) if parts else None
 return single_label(card_nodes(nodes),"dictation_guide_queue_state")
NORMAL="처리 상태: 정상 범위"
BEHIND="처리 상태: 순차 처리 중"
LOST="처리 상태: 일부 입력 누락"
# Exact visible compact routes in DictationGuidePresentation.kt at da34c4316.
# Identical labels for multiple fallback variants remain indistinguishable at this surface.
DENSITY_ROUTES=frozenset(("모노","스테레오·인식0번","모노(확인 실패)","모노(경로 불가)","모노(구성 없음)",
 "모노(경로 없음)","모노(마이크정보 없음)","모노(정보 오류)","모노(세션 불일치)","모노(구성 변경)",
 "모노(경로 부적합)","모노(경로 불일치)","모노(형식 불일치)","모노(채널 미확인)","모노(입력 비활성)",
 "모노(경로 변경/오류)","모노(채널 복제)","모노(버퍼 오류)","모노(초기화 실패)","모노(시작 실패)",
 "모노(읽기 오류)","모노(마이크 거부)","모노(요청경로 불일치)"))
# New TRYING_VOICE_RECOGNITION maps to the same non-ready compact label.
R1546_ROUTES=DENSITY_ROUTES
def density_parts(nodes):
 card=card_nodes(nodes)
 if not card:return None
 # Only the real compact header's one current-state label. No unrelated status,
 # historical feed, or old separate tags can synthesize current state.
 headers=tagged(card,"dictation_guide_header")
 if len(headers)!=1:return None
 label=single_label(card,"dictation_guide_current_state")
 if label is None or single_label(descendants(headers[0]),"dictation_guide_current_state")!=label:return None
 parts=label.split(" · ")
 return parts if len(parts)==3 else None
def observed_utterance(card,profile):
 if profile==R1593:
  from latest_utterance_observation import observe_multi
  return observe_multi(card)
 return observe_utterance(card,allow_lanes=profile==R1546)

def renderer_ready(nodes,profile=RENDERER):
 card=card_nodes(nodes)
 if not card:return False
 if profile in DENSITY_PROFILES:
  parts=density_parts(nodes)
  if not parts or parts[0]!="마이크 활성" or parts[1] not in DENSITY_ROUTES:return False
 elif single_label(card,"dictation_guide_current_state")!="마이크 활성 · 모델 준비됨":return False
 stop=tagged(card,"dictation_stop_capture")
 if len(stop)!=1 or stop[0].get("enabled")!="true" or single_label(card,"dictation_stop_capture")!="받아쓰기 중지":return False
 if tagged(card,"dictation_cancel_preparation") or any(x in phrases(card) for x in ("자동 받아쓰기 켜기","받아쓰기 다시 시작","받아쓰기 중지 중")):return False
 # r1510 genuine idle settle can collapse the waiting slot while the actual
 # current ACTIVE header, route and enabled Stop remain authoritative.
 if profile in VAD_PROFILES:return observed_utterance(card,profile)["kind"]!="ambiguous" and queue_state(nodes,profile) in (NORMAL,BEHIND)
 return bool(tagged(card,"local_dictation_live_progress") or tagged(card,"local_dictation_live_preview")) and queue_state(nodes,profile) in (NORMAL,BEHIND)
# Exact labels from DictationStereoTrial.kt at audited renderer source. These indicate
# route state only: not stereo ASR or source location. Terminal denial/open-failure excluded.
FALLBACKS=(
 "스테레오 확인 실패","스테레오 경로 확인 불가","스테레오 구성 정보 없음","스테레오 연결 경로 정보 없음",
 "스테레오 마이크 정보 없음","스테레오 정보 읽기 오류","스테레오 정보 확인 오류","스테레오 세션 불일치",
 "스테레오 구성 변경","스테레오 입력 경로 부적합","스테레오 경로 정보 불일치","스테레오 형식 불일치",
 "독립 채널 매핑 확인 불가","스테레오 입력 비활성","스테레오 경로 변경/읽기 오류","스테레오 채널 신호 복제 확인",
 "스테레오 최소 버퍼 조회 실패","스테레오 최소 버퍼 ERROR_BAD_VALUE","스테레오 녹음기 초기화 실패",
 "스테레오 입력 시작 실패","스테레오 데이터 읽기 오류","스테레오 채널 데이터 형식 오류",
 "스테레오 읽기 ERROR_BAD_VALUE","스테레오 읽기 ERROR_INVALID_OPERATION","스테레오 읽기 ERROR_DEAD_OBJECT",
 "내장 마이크 경로 요청 거부","요청한 마이크와 실제 경로 불일치")
ROUTES={"현재 입력: 모노","현재 입력: DIRECT 스테레오 캡처 확인 · 인식은 채널 0"}|{"현재 입력: "+v+" · 모노 복귀" for v in FALLBACKS}
def renderer_route(nodes,profile=RENDERER):
 if profile in DENSITY_PROFILES:
  parts=density_parts(nodes)
  return "Guide 입력: "+parts[1] if parts and parts[0]=="마이크 활성" and parts[1] in DENSITY_ROUTES else None
 v=single_label(card_nodes(nodes),"dictation_capture_route_status")
 return v if v in ROUTES else None
def quiet_ready(nodes,profile=RENDERER):
 card=card_nodes(nodes)
 if profile in VAD_PROFILES:return bool(renderer_ready(nodes,profile) and renderer_route(nodes,profile) and
    queue_state(nodes,profile)==NORMAL and observed_utterance(card,profile)["kind"] in ("quiet","waiting"))
 progress=tagged(card,"local_dictation_live_progress")
 return bool(renderer_ready(nodes,profile) and renderer_route(nodes,profile) and queue_state(nodes,profile)==NORMAL and
   len(progress)==1 and single_label(descendants(progress[0]),"dictation_live_horizontal_body")=="(대기 중)…" and
   not tagged(card,"local_dictation_live_preview"))
def quality_sample(nodes,now,profile=RENDERER):
 card=card_nodes(nodes)
 progress=tagged(card,"local_dictation_live_progress")
 previews=tagged(card,"local_dictation_live_preview")
 # Actual recognized-tagged body only, never prefix, archived rows, detached raw code.
 bodies=[]
 for row in previews:
  body=single_label(descendants(row),"dictation_live_horizontal_body")
  if body:bodies.append(body)
 idle=bool(progress) and all(single_label(descendants(x),"dictation_live_horizontal_body")=="(대기 중)…" for x in progress) and not previews
 result={"ns":now,"idle":idle,"nonidle":bool(progress or previews) and not idle,
         "preview_bodies":bodies,"queue":queue_state(nodes,profile),"route":renderer_route(nodes,profile)}
 if profile in VAD_PROFILES:
  result["utterance"]=observed_utterance(card,profile)
  if profile==R1593:
   result["preview_bodies"]=[v for row in result["utterance"].get("rows",[]) for v in row["lexical"]]
  if profile==R1546:
   u=result["utterance"]
   result["preview_bodies"]=list(u["lanes"].values()) if u.get("lanes") else ([u["text"]] if u["kind"]=="preview" and u["text"] else [])
  result["idle"]=result["utterance"]["kind"] in ("quiet","waiting")
  result["nonidle"]=result["utterance"]["kind"] in ("neutral","progress","preview")
 return result
def expected_word(body,wanted):
 # Remove opaque base64/hex after the explicit acoustic marker, and parenthetical
 # stage text. Latin expected words need word boundaries; Korean permits particles.
 safe=re.sub(r"=[A-Za-z0-9+/=_-]+","",body)
 safe=re.sub(r"\([^)]*\)","",safe).lower()
 return any((re.search(r"(?<![a-z0-9])"+re.escape(w.lower())+r"(?![a-z0-9])",safe) if w.isascii() else w in safe) for w in wanted)
def quality_verdict(samples,start,end,final,wanted):
 inside=[x for x in samples if start<=x["ns"]<=end]
 eligible=[x for x in samples if start<=x["ns"] and (final is None or x["ns"]<final)]
 hits=[x["ns"] for x in eligible if any(expected_word(b,wanted) for b in x["preview_bodies"])]
 first=min(hits,default=None)
 delay=(first-start)/1e6 if first is not None else None
 tail=(final-end)/1e6 if final is not None else None
 return {"in_stream_samples":len(inside),"idle_scope":"observed PCM stream samples; may include leading/trailing silence; not continuous voice activity",
   "routes_observed":list(dict.fromkeys(x.get("route") for x in samples)),
   "route_changed":len({x.get("route") for x in samples})>1,
   "idle_verdict":("unobserved" if not inside else
   "idle_only_in_observed_stream_samples" if all(x["idle"] for x in inside) else
   "nonidle_progress_observed" if any(x["nonidle"] for x in inside) else "no_live_state_observed"),
   "expected_word_during_stream":any(t<=end for t in hits),
   "expected_word_before_final":first is not None and final is not None,
   "preview_verdict":"expected_word_observed" if first is not None else ("no_expected_word_observed" if eligible else "unobserved"),
   "first_expected_word_from_stream_start_ms":delay,
   "final_row_after_stream_end_ms":tail,
   "first_word_goal_2s_met":None if delay is None else delay<=2000,
   "final_goal_5s_met":None if tail is None else 0<=tail<=5000,
   "numeric_queue_status":"NOT_RUN: no independently authenticated MCP numeric probe"}
