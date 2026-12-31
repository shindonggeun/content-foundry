"""임시 API 를 부르는 클라이언트와, 1차 확인을 받을 수 있는 콘텐츠의 준비. 화면이 쓰는 경로만 쓴다."""
import hashlib
import http.cookiejar
import json
from pathlib import Path
import urllib.error
import urllib.request
import uuid

DRAFT = json.loads(Path(__file__).with_name("draft.json").read_text(encoding="utf-8"))
CLIP_SIZE = {"width": 540, "height": 960}  # sample-media.mjs 의 sunriseClip


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """임시 API 밖으로 세션을 들고 나가지 않는다."""

    def redirect_request(self, *_):
        return None


class Response:
    def __init__(self, status, headers, body):
        self.status, self.headers, self.body = status, headers, body

    @property
    def json(self):
        return json.loads(self.body)


class LocalApi:
    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}/api/v1"
        self.cookies = http.cookiejar.CookieJar()
        self.csrf = None
        self.opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), NoRedirect(), urllib.request.HTTPCookieProcessor(self.cookies))

    def login(self, login_id, password):
        self.csrf = self.call("POST", "/auth/login", {"loginId": login_id, "password": password}).json["csrfToken"]

    @property
    def secrets(self):
        return [self.csrf, *(cookie.value for cookie in self.cookies)]

    def call(self, method, path, body=None, expect=200, key=None, etag=None):
        """[expect] 와 다른 상태면 실패한다. 응답의 본문에는 비밀값이 없어 이유에 그대로 적는다."""
        headers = {}
        data = body
        if body is not None and not isinstance(body, bytes):
            data = json.dumps(body).encode()
        if body is not None:
            headers["Content-Type"] = "application/octet-stream" if isinstance(body, bytes) else "application/json"
        if method != "GET":
            headers["X-CSRF-Token"] = self.csrf or ""
            headers["Idempotency-Key"] = key or str(uuid.uuid4())
        if etag:
            headers["If-Match"] = etag
        request = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(request, timeout=60) as reply:
                response = Response(reply.status, reply.headers, reply.read())
        except urllib.error.HTTPError as failure:
            with failure:
                response = Response(failure.code, failure.headers, failure.read())
        if response.status != expect:
            raise RuntimeError(f"{method} {path}: {response.status} (기대값 {expect}) {response.body[:2000].decode(errors='replace')}")
        return response

    def get(self, path):
        return self.call("GET", path).json

    def create_channel(self):
        slug = f"flow-{uuid.uuid4().hex[:12]}"
        body = {"slug": slug, "name": f"시험 채널 {slug}", "locale": "ko-KR", "zoneId": "Asia/Seoul"}
        return self.call("POST", "/channels", body, 201).json["channelId"]

    def upload(self, channel, path, duration_ms):
        data = path.read_bytes()
        asset = self.call("POST", "/assets/uploads", {
            "channelId": channel, "kind": "VIDEO", "mediaType": "video/mp4", "sizeBytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(), "durationMs": duration_ms, "sourceNote": "시험용 합성 영상",
        }, 201).json["assetId"]
        self.call("PUT", f"/assets/{asset}/content", data, 204)
        self.call("POST", f"/assets/{asset}/complete")
        return asset


class Content:
    """근거를 승인하고 장면마다 영상을 연결해 1차 확인을 기다리는 콘텐츠."""

    def __init__(self, api, channel, clips, label):
        self.api, self.channel = api, channel
        question = f"종이배는 물결을 따라 어떻게 움직일까? {label}"
        candidate = api.call("POST", f"/channels/{channel}/topic-candidates", {"kind": "MANUAL", "question": question}, 201).json["candidate"]
        self.topic = api.call("POST", f"/topic-candidates/{candidate['candidateId']}/select").json["topicId"]
        content = api.call("POST", f"/topics/{self.topic}/contents", expect=201).json
        self.id = content["contentId"]
        self.path = f"/contents/{self.id}"
        self.thread = "/conversations/" + api.call("POST", f"/channels/{channel}/conversations", {"contentId": self.id}, 201).json["conversationId"]
        self.approve_evidence(question)
        message = self.import_answer("SCRIPT_DRAFT", question, DRAFT)
        api.call("POST", f"{self.thread}/drafts", {"contentId": self.id, "messageId": message}, 201, etag=f'"{content["version"]}"')
        self.revision = api.get(f"{self.path}/revisions/1")
        for scene, clip in zip(self.revision["scenes"], clips, strict=True):
            self.link(scene, clip)
        subject = {"subjectVersion": self.revision["revisionNo"], "subjectHash": self.revision["scriptSubjectHash"]}
        api.call("POST", f"/revisions/{self.revision['revisionId']}/script-review-requests", subject)

    def import_answer(self, answer_format, question, answer):
        body = {"importedFrom": "OTHER", "format": answer_format, "question": question, "answer": json.dumps(answer, ensure_ascii=False)}
        return self.api.call("POST", f"{self.thread}/imports", body, 201).json["answer"]["messageId"]

    def approve_evidence(self, question):
        """가짜 원문은 사실의 근거로 저장되지 않는다. 근거 없이 승인할 수 있는 의견만 담는다."""
        claims = [{"statement": "물 위의 종이배는 보기 좋다.", "scope": "이 시험의 합성 대본", "type": "OPINION", "evidence": []}]
        message = self.import_answer("RESEARCH_DRAFT", question, {"claims": claims})
        self.api.call("POST", f"{self.thread}/research-drafts", {"messageId": message, "topicId": self.topic}, 201)
        research = self.api.get(f"/topics/{self.topic}/research")["research"]
        self.api.call("POST", f"/topics/{self.topic}/evidence-approvals", {
            "decision": "APPROVE", "subjectVersion": research["researchRevision"], "subjectHash": research["evidenceSubjectHash"],
        }, 201)

    def link(self, scene, clip):
        path = f"/revisions/{self.revision['revisionId']}"
        etag = self.api.call("GET", f"{path}/scene-videos").headers["ETag"]
        body = {"assetId": clip, "tool": "MUSE", "visibleWatermark": False, **CLIP_SIZE, "durationMs": scene["durationMs"],
                "hasAudio": True, "voiceChecked": True}
        self.api.call("PUT", f"{path}/scenes/{scene['sceneId']}/video", body, etag=etag)

    def edit_script(self):
        """첫 장면의 자막만 바꾼 새 대본."""
        etag = self.api.call("GET", self.path).headers["ETag"]
        first, *others = DRAFT["scenes"]
        self.api.call("PATCH", self.path, {"title": DRAFT["title"], "scenes": [{**first, "caption": "하얀 종이배"}, *others]}, etag=etag)

    def review(self):
        """1차 확인 화면이 보여 줄 값과, 그대로 보낼 접수의 본문."""
        seen = self.api.get(f"{self.path}/first-review")
        if seen["problems"] or seen["voiceSource"] != "SCENE_VIDEO" or not seen["acceptanceEnabled"]:
            raise RuntimeError(f"1차 확인을 접수할 수 없습니다: {seen['problems']} {seen['voiceSource']} {seen['acceptanceEnabled']}")
        return {
            "topicHash": seen["topic"]["subjectHash"], "researchRevision": seen["evidence"]["subjectVersion"],
            "evidenceHash": seen["evidence"]["subjectHash"], "revisionNo": seen["script"]["subjectVersion"],
            "scriptHash": seen["script"]["subjectHash"], "productionHash": seen["production"]["subjectHash"],
            "productionSettingsVersion": seen["productionSettingsVersion"], "lastScriptDecisionId": seen["lastScriptDecisionId"],
        }

    def accept(self, reviewed, key=None, expect=202):
        return self.api.call("POST", f"{self.path}/first-approvals", reviewed, expect, key=key).json

    @property
    def state(self):
        return self.api.get(self.path)["state"]
