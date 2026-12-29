# LAN 파일 공유 앱 — 설계서 v2.0 (가칭: **WaveShare**)

> **핵심 목표**: 같은 Wi-Fi의 Android 단말 간 **AirDrop / Quick Share급 상용 완성도(UI/UX · 안정성 · 보안 · 기능)**를 제공하면서, **갤럭시탭 A6 (Android 5.1.1~8.1, RAM 1.5~2 GB)**부터 최신 Android 폰까지 단일 APK로 매끄럽게 동작한다.

---

## 1. 타깃 단말 및 성능 전략

| 항목 | 갤럭시탭 A6 7.0 (`SM-T280/T285`) | 갤럭시탭 A6 10.1 (`SM-T580/T585`) | 최신 Android 폰 |
| --- | --- | --- | --- |
| 최종 Android | **5.1.1 (API 22)** | **8.1.0 (API 27)** | 14~16 (API 34~36) |
| RAM / 저장 | 1.5 GB / 8 GB + microSD | 2 GB / 16~32 GB + microSD | 8~16 GB / 256 GB+ |
| Wi-Fi | 2.4 GHz (b/g/n) | 2.4/5 GHz (a/b/g/n/ac) | Wi-Fi 6/7 |

- **`minSdk = 22` / `targetSdk = 35` / `compileSdk = 35`**
- **Kotlin + Material 3 XML (ViewBinding)** + **Core Library Desugaring**
  - Compose 대비 저사양 RAM·초기 프레임·APK 크기(약 6~9 MB)에서 압도적으로 유리하며, Material 3 디자인 토큰·모션·다크모드를 동일하게 구현
- **Adaptive Performance Tier**
  - `ActivityManager.isLowRamDevice()` 또는 API ≤ 23일 때 자동 **경량 모드**(블러·파티클 축소, 썸네일 캐시 25 MB 제한, 동시 청크 버퍼 축소) 적용 → Tab A6 60 fps 유지

---

## 2. 아키텍처 (클린 4계층 + 상태 머신)

```
┌────────────────────────────────────────────────────────────────┐
│  Presentation Layer (Material 3 XML + ViewModel + StateFlow)   │
│  • Phone 1-pane / Tablet(sw600dp) 2-pane 반응형 레이아웃        │
│  • Radar • Pairing Modal • Queue • History • Clipboard • Setup │
├────────────────────────────────────────────────────────────────┤
│  Orchestration Layer (TransferForegroundService)               │
│  • Persistent Job DB (SQLite/Room) — 전송 상태 머신 영속화       │
│  • WifiLock(HIGH_PERF) + Partial WakeLock + 알림창 제어         │
│  • System Share Sheet (ACTION_SEND / ACTION_SEND_MULTIPLE)     │
├────────────────────────────────────────────────────────────────┤
│  Protocol & Security Layer                                     │
│  • Dual Discovery: UDP Beacon + mDNS(NSD) + QR/IP Fallback     │
│  • Zero-Trust Handshake: ECDH P-256 + HKDF + 6자리 SAS 코드     │
│  • Transport: AES-256-GCM AEAD 청크(고유 Nonce + Seq 방어)      │
│  • Reliability: CRC32 청크 + SHA-256 파일 + Offset Resume      │
├────────────────────────────────────────────────────────────────┤
│  Storage Layer (StorageAdapter)                                │
│  • SAF (ACTION_OPEN_DOCUMENT_TREE) + 영구 권한 + 폴더 프리셋    │
│  • 저장 전 여유 공간 사전 검증 + `.part` 원자적 커밋            │
│  • API 22~28 삼성 구형 ROM SD카드 선택 예외 → 레거시 경로 폴백  │
└────────────────────────────────────────────────────────────────┘
```

---

## 3. 최신 상용 수준 UI/UX 설계

- **디자인 시스템**: Material 3 (`Light / Dark / System`), 둥근 카드·BottomSheet·명확한 타이포 계층·햅틱 피드백
- **태블릿 가로 최적화 (`sw600dp`)**: 갤럭시탭 A6 10.1 등 가로 화면에서 **좌측 주변 기기/메뉴 + 우측 전송 큐/히스토리 2-pane** 레이아웃
- **원형 레이더 화면**: 경량 `Canvas` 기반 탐색 파동 + 기기별 아이콘(폰/태블릿), **신뢰 기기 뱃지**, **Wi-Fi 속도/대역 표시**, **마지막 연결 기록**
- **Android 공유 시트 연동**: 갤러리·파일관리자·브라우저에서 `[공유 → WaveShare]` 탭 한 번으로 전송 시작
- **원하는 위치 저장 UX**:
  - 수락 시트 안에 **현재 저장 경로 + 여유 공간 + [폴더 변경]** 즉시 표시
  - **"최근 사용 폴더" 칩(프리셋)** 원탭 선택 + **새 폴더 생성** 지원
  - 기기별 기본 저장 폴더 개별 기억 (예: 폰에서 오는 MP3 → SD카드 `Music/사이렌`)
- **AP Isolation 자동 진단**: 같은 공유기인데 상대가 안 보이면 원인을 감지해 `"공유기 AP 격리 가능성 → QR 코드로 연결"` 가이드 배너 노출

---

## 4. 엔터프라이즈급 안정성 (Reliability)

- **영속 전송 큐 (Persistent Job State Machine)**
  - `QUEUED → HANDSHAKING → TRANSFERRING → VERIFYING → COMMITTING → DONE / PAUSED / FAILED`
  - 앱 종료·화면 꺼짐·Wi-Fi 순간 끊김 후 재연결 시 **마지막 확정 청크 Offset에서 자동 이어받기**
- **동적 청크 크기 튜닝 (Adaptive Chunking)**
  - 느린 링크 / 저사양(Tab A6 2.4 GHz): **64 KB** (지연·버퍼 압박 최소화)
  - 고속 링크(Wi-Fi 5/6): **256~512 KB** (처리량 극대화)
- **이중 무결성 검증 & 원자적 저장**
  - 청크마다 `CRC32`(즉시 재전송) + 파일 완료 시 `SHA-256`(전체 무결성)
  - `.part` 임시 파일 작성 후 검증 통과 시 최종 파일명으로 `rename` → 손상 파일 유입 차단
  - 전송 수락 전 **저장 공간 부족 사전 경고**(실패 방지)
- **네트워크 복원력**: TCP Keep-Alive, Exponential Backoff(1→2→4→8s) 자동 재연결, 배터리 최적화 예외 원탭 안내
- **내장 진단 로그**: 문제 발생 시 타임스탬프·오류 코드·링크 속도만 담은 **익명 진단 로그** 확인·복사

---

## 5. 제로트러스트 LAN 보안 (Security)

- **앱 계층 종단간 암호화 (OS 버전 독립)**
  - 구형 Android 5.1의 낡은 TLS 이슈를 우회하기 위해 **ECDH P-256 키 교환 + HKDF-SHA256 + AES-256-GCM(AEAD)** 직접 적용
  - 모든 프레임에 **단조 증가 시퀀스 번호 + 고유 Nonce** 부여 → 도청·변조·재전송(Replay) 원천 차단
- **TOFU(Trust-On-First-Use) & 6자리 SAS 검증**
  - 최초 연결 시 양쪽 화면에 **동일 6자리 코드(또는 QR 내 공개키 지문)** 표시 → MITM 차단
  - 한 번 신뢰한 기기는 공개키 지문을 피닝해 다음 연결 시 지문 불일치면 즉시 경고·차단
- **방어적 파일·요청 처리**
  - **Path Traversal 차단** (`../`, 제어문자, 예약명 필터링)
  - **위험 확장자 경고 뱃지** (`.apk`, 스크립트 등 수신 시 수락 화면에 명확히 표시)
  - 연결 요청 **Rate-Limit** & **기기 차단 목록(Blacklist)**
  - 세션 종료 시 **메모리 내 대칭키 제로화(`zeroize`)**, 키 저장은 Android Keystore 기반 보호 래퍼(API 22 호환 폴백) 사용

---

## 6. 상용급 핵심 기능 (Feature Set)

| 구분 | 기능 | 상세 |
| --- | --- | --- |
| **전송** | 파일 & 폴더 통째로 전송 | 하위 디렉터리 구조 그대로 보존, 대량 소파일 고속 모드(옵션) |
| **전송** | 1:N 다중 수신자 전송 | 한 번에 여러 기기를 선택해 순차/병렬 발송 |
| **즉시 공유** | 텍스트 · URL · 클립보드 전송 | 복사한 링크·메모를 파일 없이 바로 상대 기기로 전송(복사/열기 액션) |
| **저장** | 원하는 위치 저장 + 충돌 정책 | 자동 번호(`(1)`) / 덮어쓰기 / 건너뛰기 / 모두 적용 |
| **협업** | 제한된 공유함(Pull 요청) | 상대가 요청하고 내가 허용한 읽기 전용 폴더의 파일만 선택 수신 |
| **신뢰** | 신뢰 기기 자동 수락(옵션) | 가족 기기 등 신뢰 목록은 매번 확인 없이 자동 수신(켜기/끄기 가능) |
| **관리** | 전송 히스토리 & 스마트 재시도 | 썸네일 미리보기 · 완료 파일 바로 열기 · 실패 항목 원탭 재전송 |
| **편의** | 수신 알림 제어 / 화면 유지 | 대용량 전송 중 화면 켜짐 유지 옵션 · 야간 무음 모드 |

---

## 7. 구현 마일스톤 (4단계)

1. **M1 — 기반 & 프로토콜 코어**: `minSdk 22` 프로젝트 세팅, ECDH/AES-GCM 프레임 프로토콜, UDP+mDNS+QR 탐색, 단위 테스트
2. **M2 — 안정 전송 & 저장소**: ForegroundService, Persistent Job DB, Offset 이어받기, CRC32/SHA-256 이중 검증, SAF + 레거시 폴백, 여유 공간 체크
3. **M3 — 상용급 UI/UX**: Material 3 라이트/다크, `sw600dp` 태블릿 2-pane, 레이더 Canvas, 수락 시트(저장 위치/위험파일 경고), 공유 시트(`ACTION_SEND`), 히스토리/클립보드 공유
4. **M4 — 고급 기능 & 검증**: 폴더 전송, 1:N 전송, 공유함(Pull), 신뢰/차단 기기, AP 격리 진단, API 22(Tab A6) / 최신 폰 실기기 테스트 및 릴리즈 APK

---

## 8. 구현 전 확인 (2가지만 정하면 바로 착수 가능)

1. **앱 이름** (가칭 `WaveShare` 그대로 갈지, 원하시는 이름 있는지)
2. **GitHub 새 저장소 생성 여부** (`@happybrown`에 private 저장소로 만들어 관리할지)
