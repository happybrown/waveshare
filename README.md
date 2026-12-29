# WaveShare (LAN File Share for Android)

같은 Wi-Fi에 연결된 두 Android 단말(구형 **갤럭시탭 A6** `API 22~27` ~ 최신 Android 폰 `API 35`) 간 **검색 → 연결 요청 → 수락 → 암호화 전송 → 원하는 위치에 저장**을 서버·인터넷 없이 수행하는 앱입니다.

## 주요 특징 (M1 스캐폴딩)
- **호환성**: `minSdk = 22` / `targetSdk = 35` / `compileSdk = 35`, Kotlin + Material 3 XML (ViewBinding)
- **적응형 UI**: 폰 1-pane / 태블릿(`sw600dp`) 2-pane 레이아웃, 저사양 자동 경량 모드(`DeviceTier`)
- **보안 코어 (`LanCrypto.kt`)**: OS 독립 `ECDH P-256 + HKDF-SHA256 + AES-256-GCM(AEAD)`, 시퀀스/Nonce 재전송 방어, 6자리 SAS 코드, 세션 종료 시 키 제로화
- **프레임 프로토콜 (`FrameCodec.kt`)**: `MAGIC + VERSION + TYPE + SEQ + LEN + CRC32 + PAYLOAD`, Path Traversal 방지, 위험 확장자(`.apk` 등) 감지
- **탐색 (`UdpDiscoveryEngine.kt`)**: UDP Broadcast Beacon (`:48555`) + `MulticastLock`
- **저장 (`StorageAdapter.kt`)**: SAF(`ACTION_OPEN_DOCUMENT_TREE`) 영구 권한 + 충돌 자동 리네이밍 + 여유 공간 체크
- **CI/CD**: `.github/workflows/android-build.yml` (푸시/PR 시 단위 테스트 + Debug APK 자동 빌드, `v*` 태그 시 GitHub Release 자동 배포)

## 설계서
전체 아키텍처와 M1~M4 마일스톤은 [`DESIGN.md`](./DESIGN.md)를 참고하세요.

## 빌드 / 배포
- **로컬**: Android Studio에서 루트 폴더 열기 → Gradle Sync → Run
- **GitHub Actions**:
  - `main` 푸시 시 자동으로 `waveshare-debug-apk` 아티팩트 생성
  - `git tag v0.1.0 && git push origin v0.1.0` 시 GitHub Release에 APK 자동 업로드
