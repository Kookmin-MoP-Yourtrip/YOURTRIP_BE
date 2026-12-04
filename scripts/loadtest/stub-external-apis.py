#!/usr/bin/env python3
"""외부 API 스텁 — 네이버 지역검색·카카오 로컬·OpenAI chat completions 를 한 포트에서 흉내 낸다.

부하테스트에서 실제 외부 호출(네이버 일일 한도, OpenAI 비용·TPM)을 없애려는 도구다. 앱 코드는 바꾸지 않고
base-url 설정만 이 서버로 돌린다(SSM env/ 의 NAVER_LOCAL_BASEURL · KAKAO_LOCAL_BASEURL · LLM_OPENAI_BASEURL).
표준 라이브러리만 쓴다 — 앱 인스턴스에 pip 설치 없이 올린다.

무엇을 재현하고 무엇을 재현하지 못하는가 (측정 문서에 그대로 적는다):
  - 재현한다: 호출 수·동시 호출·응답 지연 분포·연결 재사용, 오류율(옵션). 우리 서버의 풀·스레드·제한기·예산 거동.
  - 재현하지 못한다: 외부 API 자체의 반응(429·TPM·일일 한도), LLM 응답의 실제 품질. 이 서버의 Curator 는 항상
    목록의 앞쪽을 규칙대로 고르므로 'LLM 채움 비율'은 품질 지표가 아니라 파이프라인이 응답을 받아들였는가의 지표다.

엔드포인트:
  GET  /search/v1/local             네이버 지역검색 (5건)
  GET  /v2/local/search/keyword.json 카카오 키워드 검색 (질의 문자열을 그대로 상호명으로 돌려준다)
  POST /v1/chat/completions         OpenAI. 사용자 프롬프트로 Planner/Curator 를 구분해 스키마에 맞는 JSON 을 준다
  GET  /__stats                     호출 수·동시 호출 최대·끊긴 호출 수 (회차가 스텁이 실제로 쓰였는지 확인한다)

사용:  python3 stub-external-apis.py --port 18080 [--openai-planner-ms 4000 --openai-curator-ms 7500 ...]
"""
import argparse
import hashlib
import json
import math
import random
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

# 좌표는 서울 시청 근처 한 점을 중심으로 ±0.01°(약 1km) 안에 흩뿌린다. 지오코딩·후보 거리 필터가 서로 가까운 좌표를
# 받아야 후보가 살아남는다. 같은 질의는 항상 같은 좌표를 받는다(재현성).
CENTER_LNG, CENTER_LAT, SPREAD = 126.9780, 37.5665, 0.01

# 슬롯별 후보 공급 검색어(SlotType.searchHint)와 그에 맞는 네이버 분류·상호 접두.
SLOT_KINDS = [
    ("카페", "음식점>카페,디저트", "카페"),
    ("맛집", "음식점>한식", "식당"),
    ("체험", "레저>체험", "체험관"),
    ("쇼핑", "쇼핑>시장", "상점"),
    ("전망대", "관광,명소>전망대", "전망대"),
    ("산책로", "관광,명소>산책로", "산책로"),
    ("관광명소", "관광,명소>관광지", "명소"),
]
# 카카오 category_group_code — 이름에 박힌 종류 단어로 정한다.
KAKAO_CODES = [("카페", "CE7"), ("식당", "FD6"), ("상점", "CS2"), ("체험관", "AT4"),
               ("전망대", "AT4"), ("산책로", "AT4"), ("명소", "AT4")]

STATS = {"naver": 0, "kakao": 0, "openai_planner": 0, "openai_curator": 0, "openai_other": 0,
         "client_gone": 0, "injected_errors": 0, "in_flight": 0, "in_flight_max": 0}
LOCK = threading.Lock()
ARGS = None


def unit(seed: str, salt: str = "") -> float:
    """문자열에서 [0,1) 값을 결정적으로 뽑는다."""
    digest = hashlib.md5((salt + seed).encode("utf-8")).digest()
    return int.from_bytes(digest[:6], "big") / float(1 << 48)


def coordinate(seed: str):
    lng = CENTER_LNG + (unit(seed, "x") * 2 - 1) * SPREAD
    lat = CENTER_LAT + (unit(seed, "y") * 2 - 1) * SPREAD
    return lng, lat


def lognormal_ms(median_ms: float, sigma: float = 0.35, cap_factor: float = 3.0) -> float:
    """중앙값 median_ms 인 로그정규 지연. 꼬리는 중앙값의 cap_factor 배로 자른다."""
    if median_ms <= 0:
        return 0.0
    value = median_ms * math.exp(random.gauss(0, sigma))
    return min(value, median_ms * cap_factor)


class StubServer(ThreadingHTTPServer):
    daemon_threads = True
    # listen() 은 서버 생성 중(server_activate)에 이 값으로 호출된다. 생성 뒤에 대입하면 적용되지 않으므로
    # 클래스 속성으로 둔다. 연결이 몰릴 때 기본 대기열(5)이 부하 측정에 끼어들지 않게 한다.
    request_queue_size = 1024


class Handler(BaseHTTPRequestHandler):
    # keep-alive — reactor-netty 가 연결을 재사용한다. 1.0 이면 호출마다 연결이 새로 열려 측정이 왜곡된다.
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    # ── 공통 ──────────────────────────────────────────────────────────────────
    def _enter(self):
        with LOCK:
            STATS["in_flight"] += 1
            STATS["in_flight_max"] = max(STATS["in_flight_max"], STATS["in_flight"])

    def _leave(self):
        with LOCK:
            STATS["in_flight"] -= 1

    def _bump(self, key):
        with LOCK:
            STATS[key] += 1

    def _read_body(self) -> bytes:
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            chunks = []
            while True:
                size = int(self.rfile.readline().strip() or b"0", 16)
                if size == 0:
                    self.rfile.readline()
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            return b"".join(chunks)
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _send(self, status: int, payload, content_type="application/json; charset=utf-8"):
        body = payload if isinstance(payload, bytes) else json.dumps(payload, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            # 앱이 타임아웃·예산 취소로 이미 연결을 닫았다. 취소가 소켓까지 내려갔다는 신호다.
            self._bump("client_gone")

    def _maybe_fail(self, rate: float) -> bool:
        if rate > 0 and random.random() < rate:
            self._bump("injected_errors")
            self._send(500, {"error": "stub injected failure"})
            return True
        return False

    def _delay(self, median_ms: float):
        time.sleep(lognormal_ms(median_ms) / 1000.0)

    # ── 라우팅 ────────────────────────────────────────────────────────────────
    def do_GET(self):
        url = urlparse(self.path)
        self._enter()
        try:
            if url.path == "/__stats":
                # 복사만 잠금 안에서 한다. _send() 는 연결이 끊기면 _bump() 로 같은 LOCK 을 다시 잡는데,
                # threading.Lock 은 같은 스레드의 재획득도 막아 통계 요청과 이후 모든 호출이 멈춘다.
                with LOCK:
                    snapshot = dict(STATS)
                self._send(200, snapshot)
            elif url.path == "/search/v1/local":
                self._naver(parse_qs(url.query))
            elif url.path == "/v2/local/search/keyword.json":
                self._kakao(parse_qs(url.query))
            else:
                self._send(404, {"error": "unknown path " + url.path})
        finally:
            self._leave()

    def do_POST(self):
        url = urlparse(self.path)
        self._enter()
        try:
            body = self._read_body()
            if url.path == "/v1/chat/completions":
                self._openai(body)
            else:
                self._send(404, {"error": "unknown path " + url.path})
        finally:
            self._leave()

    # ── 네이버 ────────────────────────────────────────────────────────────────
    def _naver(self, query):
        self._bump("naver")
        text = (query.get("query") or [""])[0]
        self._delay(ARGS.naver_ms)
        if self._maybe_fail(ARGS.naver_error_rate):
            return
        kind = next((k for k in SLOT_KINDS if k[0] in text), SLOT_KINDS[-1])
        _, category, noun = kind
        items = []
        for rank in range(1, 6):
            seed = "%s|%d" % (text, rank)
            lng, lat = coordinate(seed)
            tag = int(unit(seed, "n") * 9000) + 1000
            items.append({
                "title": "<b>%s</b> %s%d" % (noun, noun, tag),
                "link": "", "category": category, "description": "", "telephone": "",
                "address": "서울 중구 스텁동 %d" % tag, "roadAddress": "서울 중구 스텁로 %d" % tag,
                "mapx": str(int(lng * 1e7)), "mapy": str(int(lat * 1e7)),
            })
        self._send(200, {"lastBuildDate": "Thu, 01 Jan 2026 00:00:00 +0900",
                         "total": len(items), "start": 1, "display": len(items), "items": items})

    # ── 카카오 ────────────────────────────────────────────────────────────────
    def _kakao(self, query):
        self._bump("kakao")
        text = (query.get("query") or [""])[0].strip()
        self._delay(ARGS.kakao_ms)
        if self._maybe_fail(ARGS.kakao_error_rate):
            return
        if not text:
            self._send(200, {"documents": [], "meta": {"total_count": 0, "pageable_count": 0, "is_end": True}})
            return
        lng, lat = coordinate("kakao|" + text)
        code = next((c for noun, c in KAKAO_CODES if noun in text), "AT4")
        # 상호명은 질의 전체다. 호출부의 이름 게이트(포함 관계)를 통과하고, "지역 + 장소" 질의라 접미가
        # 장소명과 일치해 부속 POI 로 강등되지도 않는다.
        document = {
            "id": str(int(unit(text, "id") * 10 ** 9)), "place_name": text,
            "category_name": "스텁>" + code, "category_group_code": code, "category_group_name": code,
            "phone": "", "address_name": "서울 중구 스텁동 1", "road_address_name": "서울 중구 스텁로 1",
            "x": "%.7f" % lng, "y": "%.7f" % lat, "place_url": "http://place.map.kakao.com/stub", "distance": "",
        }
        self._send(200, {"documents": [document],
                         "meta": {"total_count": 1, "pageable_count": 1, "is_end": True}})

    # ── OpenAI ────────────────────────────────────────────────────────────────
    def _openai(self, raw: bytes):
        try:
            request = json.loads(raw.decode("utf-8"))
        except ValueError:
            self._send(400, {"error": {"message": "bad json"}})
            return
        user = next((m.get("content", "") for m in reversed(request.get("messages", []))
                     if m.get("role") == "user"), "")
        if "## 채울 자리" in user:
            self._bump("openai_curator")
            self._delay(ARGS.openai_curator_ms)
            content = curator_answer(user)
        elif "여행지:" in user and "여행 일수:" in user:
            self._bump("openai_planner")
            self._delay(ARGS.openai_planner_ms)
            content = planner_answer(user)
        else:
            self._bump("openai_other")
            self._delay(ARGS.openai_planner_ms)
            content = "{}"
        if self._maybe_fail(ARGS.openai_error_rate):
            return
        text = json.dumps(content, ensure_ascii=False)
        self._send(200, {
            "id": "chatcmpl-stub", "object": "chat.completion", "model": request.get("model", "stub"),
            "choices": [{"index": 0, "finish_reason": "stop",
                         "message": {"role": "assistant", "content": text}}],
            "usage": {"prompt_tokens": max(1, len(user) // 3), "completion_tokens": max(1, len(text) // 3),
                      "completion_tokens_details": {"reasoning_tokens": 0},
                      "prompt_tokens_details": {"cached_tokens": 0}},
        })


def planner_answer(user: str) -> dict:
    location = (re.search(r"여행지:\s*(.+)", user) or [None, "여행지"])[1].strip()
    days = int((re.search(r"여행 일수:\s*(\d+)", user) or [None, "1"])[1])
    slots = ["ATTRACTION", "MEAL", "CAFE", "ATTRACTION", "MEAL"]
    return {
        "title": "%s 스텁 여행" % location,
        "concept": "스텁 서버가 만든 %s 코스" % location,
        # day 마다 권역을 달리한다. 같은 권역이면 후보 이름이 day 끼리 똑같아져 전 day 중복 제거(그라운딩)에서
        # 2일차 이후가 통째로 탈락한다 — 실제 Planner 가 day 별 다른 권역을 주는 것과 같은 조건이다.
        "days": [{"day": d, "area": "%s %d구역" % (location, d), "anchor": "%s %d구역 중심가" % (location, d),
                  "theme": "스텁 테마 %d" % d, "dayStartTime": "09:00", "slots": slots}
                 for d in range(1, days + 1)],
    }


def curator_answer(user: str) -> dict:
    """프롬프트의 '### 타입 (슬롯 a, b)' 블록과 '번호. 후보' 줄을 읽어 자리마다 후보 3개를 고른다.

    같은 타입이 여러 자리면 자리마다 시작점을 어긋나게 해 서로 다른 후보를 고른다(전 day 중복 제거는
    그라운딩의 몫이지만, 스텁이 일부러 겹치게 만들 이유는 없다).
    """
    blocks = {}
    current = None
    for line in user.splitlines():
        header = re.match(r"###\s+(\w+)\s+\(슬롯\s+([\d,\s]+)\)", line)
        if header:
            positions = [int(p) for p in re.findall(r"\d+", header.group(2))]
            current = {"positions": positions, "count": 0, "empty": False}
            blocks[header.group(1)] = current
        elif current is not None:
            if re.match(r"\d+\.\s", line):
                current["count"] += 1
            elif "후보 없음" in line:
                current["empty"] = True
    answers = []
    for block in blocks.values():
        for order, slot_index in enumerate(block["positions"]):
            count = block["count"]
            if count == 0:
                choices = [{"listIndex": None, "placeName": "스텁 추천 장소 %d-%d" % (slot_index, k)}
                           for k in range(3)]
            else:
                picked = []
                for k in range(min(3, count)):
                    picked.append((order * 3 + k) % count)
                choices = [{"listIndex": idx, "placeName": None} for idx in dict.fromkeys(picked)]
            answers.append({"slotIndex": slot_index, "choices": choices})
    answers.sort(key=lambda a: a["slotIndex"])
    return {"slots": answers}


def main():
    global ARGS
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18080)
    # 지연의 중앙값(ms). 기본값은 실호출 관측에서 가져왔다 — 설정 주석(llm.max-concurrent-calls) 기준
    # LLM 호출 1건 약 3~10초, 후보 공급(네이버)은 100~300ms 대. 실제 분포로 바꿀 때는 이 값만 고친다.
    parser.add_argument("--openai-planner-ms", type=float, default=4000)
    parser.add_argument("--openai-curator-ms", type=float, default=7500)
    parser.add_argument("--naver-ms", type=float, default=150)
    parser.add_argument("--kakao-ms", type=float, default=80)
    # 장애 시나리오용. 기본은 0(오류 없음).
    parser.add_argument("--openai-error-rate", type=float, default=0.0)
    parser.add_argument("--naver-error-rate", type=float, default=0.0)
    parser.add_argument("--kakao-error-rate", type=float, default=0.0)
    parser.add_argument("--seed", type=int, default=20260101)
    ARGS = parser.parse_args()
    random.seed(ARGS.seed)

    server = StubServer((ARGS.host, ARGS.port), Handler)
    print("stub listening on %s:%d" % (ARGS.host, ARGS.port), flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
