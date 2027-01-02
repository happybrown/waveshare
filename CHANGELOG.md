# Changelog

All notable changes to **WaveShare** are documented in this file.
Format follows [Keep a Changelog](https://keepachangelog.com/ko/1.1.0/) & Semantic Versioning.

## [0.30.4] - 2027-01-03
### Fixed
- **slowloris·온라인 SAS grinding 방어 (`transfer/TransferSession`, `transfer/TransferGuards`)**: 단계별 총 데드라인(핸드셰이크 30초, 페어링 대기 80초, 청크 무진행 60초)을 둬 1바이트씩 흘리는 연결이 수신 슬롯을 영원히 점유하지 못하게 했습니다. IP당 동시 연결 2개·분당 핸드셰이크 시도 30회로 제한하고, 빈 청크 반복 상한과 진행 알림 스로틀(250ms)을 적용했습니다.
- **EPUB/Office 구조 개수 상한 (`viewer/EpubReader`, `viewer/OfficeText`, `ui/viewer/BookViewerActivity`)**: 섹션 2000·챕터당 블록 2000·DOM walk 노드/깊이 상한, 공유 문자열 10만·문단 5만·슬라이드 2000·시트/행/셀 상한을 둬 작은 요소 수십만 개로 뷰가 폭발하지 않게 했습니다. 챕터 이미지 총 해압 바이트 예산(실패한 디코딩 포함)을 적용했습니다.
- **QR 주소/포트 제한 (`pairing/QrPairingUri`)**: 사설/링크-로컬 LAN 주소와 비특권 포트(1024 이상)만 허용합니다. 공인 IP·루프백·특권 포트로 접속해 기기 이름이 담긴 HELLO를 보내는 QR을 거부합니다. `t` 토큰은 보안 요소가 아님을 명시했습니다.
- **UDP beacon 방어 (`discovery/BeaconGuard`)**: 소스 IP당 device id 4개 상한, 신선한 id의 다른 IP 하이재킹 거부, 패킷 rate-limit과 목록 발행 디바운스를 적용했습니다.
- **저장공간 예약·`.part` TTL·수신 검증 (`service/TransferForegroundService`, `transfer/TransferSession`, `ui/MainActivity`)**: 동시 세션이 같은 여유 공간을 중복 계산하지 않도록 세션 간 예약을 도입하고, 7일 지난 `.part`를 정리하며, 총량 상한(40GB)과 sha256 64자리 hex 형식 검증을 PAIR 단계에 추가했습니다. 수락 다이얼로그는 위험 파일을 먼저 ⚠로 표시합니다.
- 단위 테스트 추가(TransferGuards, QR 거부, EPUB 블록 상한, Office 공유 문자열 상한).

## [0.30.3] - 2027-01-03
### Fixed
- **동영상 플레이어 컨트롤 겹침 수정 (`ui/viewer/MediaViewerActivity`, `ui/viewer/ViewerChrome`)**: v0.29.1에서 만든 사용자 컨트롤(중앙 이전/재생/다음, 하단 `1.0× · 화면비 · 자막 · 잠금 · 더보기`)이 Media3 `PlayerView`의 기본 컨트롤을 끄지 않은 채 그 위에 그려져 두 컨트롤 층이 겹쳤습니다. 세로 화면에서 `00:05`·`1.0×`·`00:18`이 같은 줄에 포개지고, 기본 컨트롤의 설정 톱니와 5초/15초 건너뛰기 아이콘까지 함께 보이던 문제입니다.
  - `PlayerView.useController = false`로 기본 컨트롤을 완전히 끄고, 비디오 컨트롤을 전부 직접 그립니다. 화면을 한 번 탭하면 크롬이 숨고/나타나며, 재생 중 3초 뒤 자동으로 사라지고 일시정지 중에는 유지됩니다.
  - **하단 바를 두 줄로 분리**: 1줄은 `[00:05] ───●───── [00:18]`(경과 시간·시크바·전체 시간이 서로 겹치지 않음, 드래그 탐색 지원), 2줄은 `1.0× · 화면비 · 자막 · 잠금 · 더보기`가 화면 폭을 5등분해 한 줄에 균등 배치(360dp에서도 잘리지 않고, 터치 영역 48dp 이상).
  - **중앙 이동 버튼 5종**: 이전 · 10초 뒤로 · 재생/일시정지 · 10초 앞으로 · 다음. 기본 컨트롤이 쓰던 Media3 기본값(뒤로 5초, 앞으로 15초)의 불일치를 없애고 음악 플레이어와 같은 ±10초(`AudioPlayerLogic.SEEK_STEP_MS`)로 통일했습니다.
  - 새 문자열 `viewer_media_seek`(시크바 접근성 설명) 추가.

## [0.30.2] - 2027-01-03
### Fixed
- **릴리스 워크플로 태그 고정·검증 (`.github/workflows/release.yml`, `android-build.yml`)**: 수동 실행 시 입력 태그 커밋을 체크아웃하고 릴리스 `tag_name`을 고정합니다. 이전에는 기본 브랜치 HEAD를 입력 태그 버전명으로 배포할 수 있었습니다. 빌드 전 단위 테스트, `apksigner verify` 서명 검증, `.sha256` 체크섬 파일 생성을 추가해 인앱 업데이트가 체크섬 없이 실패하지 않게 했습니다. CI는 시스템 Gradle 대신 래퍼(`./gradlew`)를 쓰고 릴리스(R8) 빌드도 검증합니다. `gradlew` 실행 비트를 켰습니다.
- **업데이트 취소-재시작 경합 (`update/UpdateDownloadManager`)**: 세션 세대(generation) 토큰을 도입해 취소·대체된 세대가 늦게 끝나도 새 세션 상태를 덮지 못하고, 재시작과 캐시 정리는 이전 다운로드 IO가 완전히 멈춘 뒤에만 시작합니다. 같은 버전 재시작에서도 같은 `.part`를 동시에 쓰지 않습니다.
- **설치 단계 회전 복원 (`update/UpdateSheet`, `update/UpdateDownloadManager`)**: 다운로드 완료 후 권한/설치 단계에서 회전해도 시트가 그 단계로 복원됩니다. 이전에는 세션을 Idle로 버려 시트가 사라졌습니다. 명시적으로 닫거나 설치가 커밋되면 세션이 끝납니다.
- **APK versionName 대조 (`update/UpdateDownload`)**: 설치 전 APK의 `versionName`이 릴리스 버전과 같은지 확인합니다. 이름만 맞고 내용이 다른 자산은 설치하지 않습니다.
- **versionCode 공식 (`app/build.gradle.kts`)**: `major*1_000_000+minor*1_000+patch`로 바꿔 minor/patch가 100을 넘어도 충돌하지 않습니다. 구 공식 마지막 릴리스 v0.30.1(code 3001)보다 v0.30.2(code 30002)가 커서 단조 증가가 유지됩니다.
- 단위 테스트 2건 추가(versionName 대조, 세대 게이트).

## [0.30.1] - 2027-01-03
### Fixed
- **동시 세션 파일 충돌 (`transfer/TransferSession`, `service/TransferForegroundService`, `util/LocalCopyGuard`)**: 같은 이름+같은 SHA를 두 세션이 동시에 받으면 동일 `.part`를 서로 깨뜨리던 문제를 고쳤습니다. 첫 세션이 재개용 정식 `.part`를 점유하고 동시 중복은 세션 고유 `.part`에 받습니다(재전송 재개는 그대로). 최종 커밋 이름은 빈 파일 생성으로 원자적으로 예약하고, 이름이 (998)까지 차면 기존 파일을 덮어쓰는 대신 저장 실패로 처리합니다. SAF 커밋은 세션 간 직렬화합니다.
- **아카이브 항목 "다른 앱으로 열기" 크래시 (`ui/FilesActivity`, `res/xml/file_paths.xml`)**: `archive-preview` 캐시 경로를 FileProvider에 등록하고, URI 발급 실패 시 크래시 대신 안내 토스트를 띄웁니다.
- **SAF 재귀·덮어쓰기 데이터 손실 (`ui/FilesActivity`, `util/LocalCopyGuard`)**: 복사·압축 재귀에 깊이 64·항목 10만 예산과 조상 검사를 넣어 불투명 document ID 제공자(Google Drive 등)에서 자기 하위 폴더 붙여넣기가 무한 재귀하지 않게 했습니다. 덮어쓰기는 임시 이름에 먼저 복사·검증한 뒤 교체하므로 실패해도 기존 파일(매핑 불가한 원본 포함)이 남습니다.
- **추출 스테이징·롤백 (`ui/FilesActivity`)**: 추출 항목을 임시 파일에 먼저 쓰고 교체하며, 선언 총량·여유 공간을 추출 전에 확인하고, 실패·취소 시 이번 추출이 새로 만든 파일을 롤백합니다.
- 단위 테스트 `LocalCopyGuardTest`에 원자적 이름 예약·이름 소진·복사 예산 테스트 3건을 추가했습니다.

## [0.30.0] - 2027-01-03
### Added
- **파일 연결 (file association, `ui/OpenFileActivity`, `viewer/ViewerKind`)**: 다른 앱(파일앱·메신저·다운로드 등)에서 파일을 열 때 WaveShare를 선택할 수 있습니다. `VIEW` 인텐트 필터에 내장 뷰어가 실제로 지원하는 형식만 등록했습니다 — 이미지·동영상·음악·텍스트(`image/*`·`video/*`·`audio/*`·`text/*`), PDF, EPUB, Office 문서(docx/xlsx/pptx), JSON/XML, APK, 폰트(ttf/otf), 압축(zip/tar/gz). `*/*` 무차별 등록은 하지 않습니다.
  - 파일명은 provider `DISPLAY_NAME` → URI 경로 순으로 얻고 확장자가 없으면 MIME 타입에서 보완합니다. 이름의 경로·제어·bidi 문자는 제거합니다.
  - 압축 파일은 파일 관리자의 아카이브 브라우저로 바로 열립니다. APK·EPUB·Office처럼 ZIP 기반인 문서는 전용 뷰어가 우선합니다.
  - URI 읽기 권한을 뷰어 액티비티까지 전달하고, 열 수 없는 파일·데이터 없음·권한 없음은 빈 화면 대신 안내 토스트 후 종료합니다. HTML 뷰어의 JS/네트워크 차단은 그대로 유지됩니다.
- 단위 테스트 `ViewerKindTest`에 파일 연결 매핑 테스트 3건(MIME→확장자, 표시 이름 해석, 아카이브 라우팅)을 추가했습니다.

## [0.29.1] - 2027-01-03
### Security
- **페어링 핸드셰이크 v3 — SAS 커밋먼트 (`security/LanCrypto`, `transfer/TransferSession`)**: 양쪽이 먼저 커밋먼트 H(역할‖공개키‖nonce)를 교환한 뒤에 키와 nonce를 공개하고, 역할·양쪽 nonce·기기 이름·핸드셰이크 버전을 길이 접두사 transcript로 묶어 SAS 코드와 HKDF salt를 유도합니다. v2에서는 보낸 쪽이 salt를 혼자 정할 수 있어 MITM이 SAS가 맞을 때까지 salt를 갈아 볼 수 있었는데, 이제 커밋먼트가 다르면 SAS 화면에 닿기 전에 중단합니다.
  - ⚠️ **구버전과 연결 불가(의도적)**: 핸드셰이크 v2(v0.29.0 이하)와는 양방향 모두 연결을 거부하며 다운그레이드 경로가 없습니다. 양쪽 기기를 함께 업데이트해야 합니다.
  - 기기 이름은 512 UTF-8 바이트로 코드 포인트를 깨지 않게 잘라 HELLO·transcript·PAIR_REQ에 같은 값을 씁니다.
### Fixed
- **파일 데이터 손실 차단 (`util/LocalCopyGuard`, `ui/FilesActivity`, `transfer/TransferSession`)**:
  - **같은 폴더 덮어쓰기 붙여넣기 원본 삭제**: 삭제 전에 canonical 경로가 겹치는지(같은 경로, 대상이 원본 안·원본이 대상 안, 심링크·하드링크) 검사해 거부하고, 알 수 있는 SAF document id에도 같은 겹침 검사를 적용합니다.
  - **읽을 수 없는 폴더의 복사 성공 처리**: `listFiles()`가 null이거나 `mkdirs()`가 실패하거나 쓰기가 짧았거나 복사 트리의 파일 수·바이트 합이 원본과 다르면 실패로 처리해 원본을 지우지 않습니다.
  - **휴지통 순서와 ID**: 항목마다 복사 → 메타데이터 `commit()` 저장 → 원본 삭제 순서로 바꾸고 실패 시 롤백하며, 휴지통 ID는 UUID로 발급하고 이미 점유돼 있으면 다시 발급합니다.
  - **SAF 자식 매칭 선형화**: 이름이 같은 자식은 해시 맵으로 먼저 1:1 확정하고, 이름이 바뀐 나머지만 파일은 길이 개수로, 폴더는 실패 후보 예산(전체 32개)·재귀 깊이 256으로 제한해 검증합니다.
  - **XLSX 공유 문자열 OOM**: 공유 문자열을 셀당 32,767자 상한과 누적 문자 예산 안에서 `<t>` 런을 join 중에 자르고, 시트 문자 예산은 셀마다 검사합니다.
- **이미지 편집 수정 (`ui/viewer/ImageViewerActivity`)**: `BitmapFactory`가 못 읽는 SVG는 AndroidSVG로 렌더해 편집하고, HEIF·AVIF 등은 API 28+ `ImageDecoder`로 폴백합니다(ImageDecoder가 이미 EXIF 회전을 적용하므로 두 번 돌리지 않음). 기록된 로컬 경로가 오래돼 못 읽으면 content URI로 폴백하고, "편집본을 준비하고 있어요" 진행 표시와 재진입 가드를 추가했으며, 회전·프로세스 종료 뒤에도 준비한 편집본을 잃지 않게 저장하고 완성본을 캐시 파일로 쓴 뒤 피커를 엽니다. JPEG 투명 픽셀은 검은색이 아닌 흰색 위에 합성합니다.
- **EPUB 이미지 총량·예산 상한 (#69, `viewer/EpubReader`, `ui/viewer/BookViewerActivity`)**: 챕터 이미지를 한 장씩 읽어 디코딩 후 바이트를 해제하고, `readImages` 총량을 32MB로 제한하며 챕터 메모리 예산을 강제(남은 예산이 2MB 미만이면 추가 이미지 건너뜀)하고, 챕터당 이미지 블록을 64개로 제한합니다.
- CI 컴파일 오류 수정: `LocalCopyGuard.newUniqueId` 호출을 명명 인자(`exists=`)로 바꿨습니다.
### Changed
- **동영상 재생 UI (삼성 갤러리 스타일, `ui/viewer/MediaViewerActivity`)**: 몰입 모드에서 컨트롤·시스템 바가 3초 뒤 함께 사라지고 탭하면 다시 나타납니다. 중앙에 큰 이전·재생/일시정지·다음 버튼을 두고, 배속 버튼에 현재 값(`1.0×`)을 표시하며, 화면비는 하단 바의 직접 버튼으로 옮겼습니다. 터치 잠금을 추가해 잠금 중에는 뒤로가기가 잠금 해제 버튼만 보여 줍니다.
- 단위 테스트 `LocalCopyGuardTest` 23건, SAS 커밋먼트·transcript 테스트, 루프백 커밋먼트 불일치·v2 거부 테스트, `OfficeTextTest` 예산 테스트 3건, EPUB 이미지 총량·블록 수 상한 테스트 2건을 추가했습니다.

## [0.29.0] - 2027-01-01
### Changed
- **팝업·다이얼로그 디자인 전면 통일 (`values/themes.xml`, `ui/WaveSheet`, `ui/DialogLayout`, `ui/WaveDialogs`)**: 기본 OS 팝업처럼 보이던 메뉴·확인창을 WaveShare Ocean 톤으로 한 번에 정리했습니다.
  - **전역 Material 다이얼로그 테마**: `materialAlertDialogTheme` / `alertDialogTheme`을 새 `ThemeOverlay.WaveShare.MaterialAlertDialog`로 지정해 모든 `MaterialAlertDialogBuilder` 확인·목록·선택·입력창이 **22dp 둥근 카드**, **굵은 18sp 제목**, **14sp 본문(줄 간격 1.35)**, **필 모양 텍스트 버튼**(긍정 오션블루 · 부정 회색 · 중립 오션블루, 14.5sp 굵게, 40dp 높이, 원형 리플)으로 통일됩니다. 표면색·글자색은 주변 테마의 `ws_*` 토큰을 그대로 따라 라이트/다크가 자동 대응합니다.
  - **음악 플레이어 시트 톤 유지**: `Theme.WaveShare.MusicSheet`에는 전용 `ThemeOverlay.WaveShare.MaterialAlertDialog.Music`(다크 `ws_music_sheet`, 바이올렛 `#FFA78BFF` 강조, 빨강 `#FFFF8A8A`)을 지정해 배속·취침 타이머·곡 정보 다이얼로그가 기존 톤 그대로 유지됩니다.
  - **내장 뷰어 다이얼로그**: `Theme.WaveShare.Viewer`는 전용 `ThemeOverlay.WaveShare.MaterialAlertDialog.Viewer`로 같은 카드·버튼을 쓰되 검은 캔버스 위 딤을 0.42 → 0.62로 진하게 했습니다(뷰어 다이얼로그의 직접 입력창·체크박스는 액티비티 테마를 따르므로 낮/밤 대비가 깨지지 않게 표면색은 기존처럼 유지).
  - **파괴적 확인 강조**: `WaveDialogs.markPositiveDanger()`로 영구 삭제·휴지통 비우기·전송 기록 지우기·바로 영구 삭제의 긍정 버튼을 위험 빨강(`colorError`)으로 표시합니다.
  - **팝업 폴백 스타일**: `popupMenuStyle` · `android:popupMenuStyle` · `listPopupWindowStyle` · `actionOverflowMenuStyle`을 16dp 둥근 카드(`bg_popup_menu`) · 1dp 스트로크 · 8dp 그림자 · 둥근 리플로 다듬어 혹시 남는 시스템 팝업도 투박하지 않게 했습니다.
- **공용 둥근 액션 메뉴 시트 `ui/WaveSheet.kt` 신규**: 하단에 떠오르는 Ocean 카드형 액션 시트로, 상단 드래그 핸들 pill · 선택적 제목/부제 · 최소 52dp 터치 행 · 둥근 리플 · 22dp 아이콘 틴트 · 선택 항목 트레일링 체크(`ic_check`) · 위험 항목 레드 강조를 지원합니다. `darkMode = false`(파일 관리자·설정)는 앱의 라이트/다크 `ws_*` 토큰을, `darkMode = true`(뷰어)는 `#1B2028` 고정 다크 크롬을 씁니다.
  - **2단 점프 0**: 새 `DialogLayout.prepareBottomSheet()`로 폭 · 하단 정렬 · 투명 배경 · 내비게이션 바 인셋 패딩을 `show()` 전에 모두 적용합니다.
  - **긴 메뉴 스크롤**: `WaveSheet.listHeightPx` / `maxListHeightPx`로 남은 화면 높이를 계산해 17개 항목(텍스트 뷰어 보기 메뉴)이나 13개 항목(파일 선택 더보기)은 카드 안에서 스크롤되고 화면 밖으로 밀려나지 않습니다.
  - 신규 리소스: `bg_sheet_menu` · `bg_sheet_menu_dark` · `bg_ripple_menu_row` · `bg_ripple_menu_row_dark` · `bg_popup_menu`와 벡터 아이콘 15종(`ic_check`, `ic_open_in_new`, `ic_rotate_right`, `ic_rotate_left`, `ic_flip`, `ic_wallpaper`, `ic_compare`, `ic_print`, `ic_bookmark`, `ic_edit`, `ic_archive`, `ic_restore`, `ic_save`, `ic_visibility`, `ic_format_size`).
- **모든 기본 OS 팝업 메뉴를 `WaveSheet`로 100% 교체 (8개 파일 12곳)**: `FilesActivity` 2곳(선택 모드 더보기 · 앱바 더보기), `TextViewerActivity` 2곳(보기 17항목 · 더보기), `ImageViewerActivity` 2곳(더보기 · 편집), `BookViewerActivity` 2곳(보기 · 더보기), `PdfViewerActivity` · `HexViewerActivity` · `HtmlViewerActivity` · `MediaViewerActivity` 각 1곳이며, 기존 조건부 항목(csv/tsv·md·html·json 보기 옵션, HEX 바이트 묶음 체크, 슬라이드쇼 상태 라벨 등)과 모든 콜백을 그대로 옮겼습니다. `FontViewerActivity`의 미사용 import도 정리해 코드에 남은 기본 팝업 메뉴가 0건입니다.
- 단위 테스트 `WaveSheetTest` 13개 추가(전체 414개): 뷰어 다크 팔레트·위험 색 분리, 행 높이 추정(정수·소수 밀도 반올림), 목록 높이 캡·빈/음수/오버플로 방어, `maxListHeightPx` 인셋·크롬 차감과 최소 높이 보장.

## [0.28.1] - 2027-01-01
### Fixed
- **EPUB 본문 이미지가 보이지 않던 문제 수정 (`viewer/EpubReader`, `ui/viewer/BookViewerActivity`)**: 텍스트만 추출하고 `<img>`·SVG `<image>`를 버리던 리더가 이제 본문 순서대로 이미지도 읽습니다. 표지·삽화 전용 챕터도 빠지지 않습니다.
  - `EpubReader.Section`에 순서 있는 `blocks`(`Block.Text` / `Block.Image`)를 추가하고 기존 `text` 필드는 그대로 유지했습니다. `extractBlocks`가 `<img src>`와 SVG `<image href / xlink:href>`를 파싱합니다.
  - 상대 경로는 `%20` 등 URL 디코딩과 `..` 정규화를 거쳐 ZIP 엔트리와 대소문자까지 맞춥니다. 아카이브 루트를 벗어나는 `..` 경로(인코딩 우회 포함)는 차단하고, `http(s)://`·`data:` 등 외부 URI는 무시해 네트워크 요청이 0회입니다.
  - 이미지 바이트는 `SafeRead.readBytesLimited`로 엔트리당 8MB 상한을 적용해 ZIP 폭탄을 막습니다(`readImageBytes` / `readImages`).
  - `BookViewerActivity`는 이미지가 있는 챕터만 텍스트와 이미지를 한 스크롤 컬럼에 순서대로 배치합니다(텍스트 전용 챕터·오피스 문서는 기존 단일 TextView 유지). 이미지는 화면 폭에 맞춰 파워오브2 샘플링(`ImageSampling.chooseSample`)과 챕터별 메모리 예산(일반 24MB / 저사양 8MB)으로 안전하게 디코딩하고, `alt`는 작은 캡션으로 표시하며, 탭하면 핀치 줌 다이얼로그로 더 크게 볼 수 있습니다. 테마·글자 크기는 본문·캡션에 일관 적용되고, 챕터 이동·종료 시 비트맵을 해제하며 `loadToken`으로 늦은 결과의 덮어쓰기를 막습니다.
- 단위 테스트 `EpubReaderTest`에 10개를 추가했습니다(인라인 `<img>` 순서, SVG `<image>`의 `xlink:href`·`href`, 표지 전용 챕터 유지, 상대 경로·URL 디코딩, path traversal 차단, 외부·`data:` URI 무시, 없는 엔트리 무시, 이미지 바이트 상한·대소문자 폴백, 이미지 챕터 절단 안내 유지).

## [0.28.0] - 2027-01-01
### Added
- **턴테이블 음악 플레이어 UI (`ui/viewer/MusicPlayerUi`, `TurntableView`, `WaveformSeekView`, `SpeedSliderView`, `AudioMetadataReader`, `MediaViewerActivity`)**: 오디오(음악) 파일을 열면 영상용 `PlayerView` 대신 전용 음악 플레이어 화면으로 열립니다. 영상 재생 UI·기존 `PlaybackService`·`ViewerSource`/캐시·ZIP 재생목록·이어보기·보안 원칙은 그대로입니다.
  - **상단 바**(딥 다크 `#0B0B0F`): 아래 꺾쇠 닫기(48dp), 가운데 `재생 중` + 폴더/아카이브/출처 이름(`ZIP` 폴백), 오른쪽 ⓘ 정보(파일 정보·공유·다른 앱으로 열기).
  - **히어로 턴테이블 (`TurntableView`, 순수 Android Canvas)**: 흰 데크 카드·경첩·그루브/광택 바이닐·중앙 원형 앨범 아트(임베드 커버, 없으면 브랜드 그라데이션 음표 라벨)·피벗 톤암(컬러 스트라이프 카트리지). 재생 중 LP가 부드럽게 회전(12초/바퀴)하고 톤암이 음반 위로 스윙(15°), 일시정지 시 LP 정지 + 톤암 파킹 복귀. `onPause`/`onStop`/`onDestroy`/detach에서 애니메이터를 취소해 누수 없음.
  - **곡 정보**: 25sp 굵은 제목 단일 줄 가로 마퀴, 아티스트·앨범명. `MediaMetadataRetriever`로 백그라운드 추출(`release()` finally, 태그 없으면 파일명/폴더명 폴백, 커버 아트는 320px 이하로 샘플링, ZIP 엔트리는 캐시 파일에서 읽음).
  - **그라데이션 파형 스크럽바 (`WaveformSeekView`)**: 라운드 막대 44개 — 재생 구간 시안→블루, 미재생 구간 바이올렛→로즈→앰버, 현재 위치는 글로우가 있는 흰 둥근 썸. 탭·드래그 탐색, 왼쪽 경과 `0:36` / 오른쪽 남은 `-5:18`(tnum). 파형은 파일 해시 기반 결정론적 생성이라 대용량 파일·ZIP에서도 I/O·OOM 위험이 없습니다.
  - **트랜스포트**: 셔플(켜짐 시 퍼플 강조), 이전/다음 곡, `#4E8CFF → #9B5CFF → #D96BFF` 그라데이션 원형 재생/일시정지 버튼(84dp, 외곽 링·리플), 반복 OFF → ALL → ONE(아이콘 변경 + 강조).
  - **유틸리티 줄**: `-10s`/`+10s`, 배속 캡슐(`1×` 라벨 탭 → 0.75×/1.0×/1.25×/1.5×/2.0× 선택, 캡슐 안 미니 슬라이더 드래그 0.05× 스냅), 취침 타이머(끄기/10/20/30/60분/이 곡이 끝나면 — 활성 시 강조·남은 시간 설명·만료 시 자동 일시정지), 재생목록 바텀시트(현재 곡 강조, 탭하면 즉시 이동).
  - **재생 연동**: 셔플 순서(현재 곡부터 결정론적 셔플), 반복 순환, 곡 끝 자동 넘김(한 곡 반복·전체 반복·큐 끝 정지·취침 타이머 우선), 이어보기 위치 저장 유지, 미디어 알림에서 다시 열었을 때 플레이어 배속 동기화.
- 순수 로직 `AudioPlayerLogic` + 단위 테스트 `AudioPlayerLogicTest` 44개 추가(전체 391개): 시간/남은 시간/카운트다운 포맷, 반복 순환, 선형·셔플 인덱스(자동/수동, 반복별), 셔플 순서 생성, 탐색·진행률, 배속 클램프/스냅/포맷/슬라이더 매핑, 취침 타이머, 결정론적 파형 생성·정규화, 파일명/폴더/아카이브/태그 폴백.
### Changed
- 오디오 파일은 전용 음악 플레이어 UI, 영상 파일은 기존 영상 UI로 열립니다. 음악 화면의 시트(정보·배속·취침 타이머·재생목록)는 앱 테마와 무관하게 어두운 `Theme.WaveShare.MusicSheet`를 사용합니다.

## [0.27.0] - 2027-01-01
### Fixed
- **변경 내역이 앱에 포함되지 않던 문제 수정 (`app/build.gradle.kts`)**: v0.26.0에서 `assets/CHANGELOG.md`가 APK에 빠져 "이전 변경 내역"이 항상 비어 있었습니다. Copy 태스크를 `assets.srcDir(...)`에 넘기는 방식은 AGP 8의 자산 병합에 반영되지 않아, `@OutputDirectory`를 가진 `copyChangelog` 태스크를 variant API(`variant.sources.assets.addGeneratedSourceDirectory`)로 연결했습니다. `assembleDebug` APK 안에 `assets/CHANGELOG.md`(28,167 bytes)가 실제로 포함됨을 확인했습니다.
### Changed
- **변경 내역 화면 상용 수준 개편 (`update/ChangelogText`, `ui/ChangelogDialog`, `ui/SettingsActivity`)**: `CHANGELOG.md`를 버전별 구조(`VersionEntry`·`Section`·`Line`, `Category`)로 파싱해 전용 시트로 보여 줍니다. 최신 버전은 **최신** 배지와 오션 블루 테두리로 펼쳐 두고, 이전 버전은 카드를 눌러 접기/펼치기; 섹션은 한국어 색상 칩(추가·수정·변경·보안·제거·지원 중단)과 하위 항목 들여쓰기, 날짜는 `2027년 1월 1일` 형식, 라이트/다크 테마 색상(`ws_*`)을 따르며 `DialogLayout.prepareCenteredSheet`로 첫 프레임부터 최종 폭·위치로 뜹니다. 기존 `ChangelogText.format()`은 호환 유지합니다.
- **내장 뷰어 공통 상단·하단 바 정리 (`ui/viewer/ViewerChrome`)**: 사진·미디어·PDF·텍스트·전자책·HTML·HEX·폰트·APK 뷰어의 툴바를 56dp 높이, 48dp 터치 영역의 뒤로가기 아이콘, 굵은 제목(16sp)과 tnum 숫자 알약(`1 / 12`)으로 통일했습니다. 전체 화면 뷰어(사진·미디어·PDF)는 `#99000000` 막대 대신 위/아래 투명 그라데이션 스크림을 쓰고, 문서형 뷰어는 어두운 단색 바(`#14181D`)를 씁니다. 하단 바 버튼은 최소 48dp 높이·리플·단일 줄 말줄임이며, 이전/다음은 ‹ › 문자 대신 셰브론/스킵 아이콘으로 바꾸고 첫·끝 항목에서는 흐리게 비활성화합니다. 페이지가 바뀌면 알약 숫자와 화살표 상태가 함께 갱신됩니다.
### Added
- 단위 테스트 `ChangelogTextTest`에 구조화 파싱 테스트 6개를 추가했습니다(버전·날짜 순서, 한국어 배지 매핑, 중첩 항목, 항목 수, 이어지는 줄, `v` 접두 버전).

## [0.26.0] - 2027-01-01
### Added
- **이전 변경 내역 보기**: 설정 → 앱 정보 및 업데이트에서 "이전 변경 내역" 버튼으로 지난 버전들의 변경 내용을 볼 수 있다. `CHANGELOG.md`를 빌드 시 앱에 포함해 오프라인에서도 읽을 수 있다 (`ChangelogText`, `SettingsActivity.showChangelog`).

## [0.25.2] - 2027-01-01
### Fixed
- **인앱 업데이트 검증 실패 수정 (`update/UpdateDownload`)**: 정상 릴리스 APK인데도 "서명이 달라 설치할 수 없어요"로 실패하던 문제를 고쳤다. Android 13에서 `getPackageArchiveInfo()`에 `GET_SIGNING_CERTIFICATES`만 넘기면 `signingInfo`가 null로 돌아오는 알려진 버그(issuetracker 243324820) 때문에 서명 집합이 비어 항상 검증에 실패했다. 이제 `GET_SIGNATURES`를 함께 넘기고, 현재 서명자·회전 이력·레거시 서명 배열을 합쳐 비교한다.
  - 검증 실패 사유를 구분해 표시한다: 체크섬 없음, 체크섬 불일치, 서명 불일치, APK 읽기 실패, 새 버전 아님 (`UpdateDownload.Failure`, `UpdateSheet`).

## [0.25.1] - 2027-01-01
### Fixed
- **뷰어 완성도 후속 개선 (v0.25.0 리뷰 권장 사항 반영)**:
  - 큰 EPUB 챕터·DOCX·XLSX 공유 문자열이 상한을 넘으면 통째로 안 열리던 것을, 읽을 수 있는 앞부분을 절단 안내와 함께 보여 주도록 바꿨다 (`EpubReader`, `OfficeText`). EPUB 본문에 섞이던 `script`/`style` 내용을 빼고 표 셀을 탭으로 구분한다.
  - 사진 편집: 2048/1080 줄이기가 정확한 픽셀 크기로 저장되고, 회전·반전·압축은 더 이상 조용히 축소되지 않는다. PNG/WebP는 투명도를 유지한 채 PNG로 저장한다 (`ImageViewerActivity`, `ImageSampling.scaledSize`).
  - 미디어: 홈으로 나가면 영상이 일시정지됐다가 돌아오면 이어 재생되고, 음악은 화면을 꺼도 끊기지 않으며(`WAKE_MODE_LOCAL`) 미디어 알림을 누르면 뷰어로 돌아온다 (`MediaViewerActivity`, `PlaybackService`).
  - 뷰어 캐시: 시계 오차로 미래 시각이 찍힌 파일이 영원히 보호되지 않도록 했다 (`ViewerCache`).
  - 깨진 GIF는 빈 화면 대신 오류 안내와 "다른 앱으로 열기"를 보여 주고, 빠르게 넘길 때 이전 사진의 오류가 새 사진에 뜨지 않도록 했다.
  - 파일 목록에서 파일을 짧게 누르면 내장 뷰어로 먼저 열리고, 지원하지 않는 형식만 외부 앱으로 넘어간다. 길게 누르기 메뉴의 "다른 앱으로 열기"는 그대로 외부 앱을 쓴다. ZIP 안 파일도 같다.
  - 폰트·HTML 뷰어에서도 같은 폴더의 이전/다음 파일로 넘길 수 있다 (제목에 위치 표시).
  - 재생·열람 중인 캐시 파일이 정리 과정에서 지워지지 않고, ZIP 추출·문서 복사가 일시적으로 실패하면 한 번 다시 시도한다.
  - "용량 줄이기"는 PNG/WebP에서도 실제로 줄어들도록 JPEG로 저장하고, 투명 영역은 검게 나오지 않도록 흰 배경에 합성한다. GIF 로딩은 페이지가 재활용될 때 취소해 이전 이미지가 새 페이지에 그려지지 않는다.

## [0.25.0] - 2027-01-01
### Added
- **파일 뷰어 모음 (사진·텍스트·HEX·PDF·EPUB·오피스·미디어·폰트·APK·HTML)** — 파일 목록에서 파일을 누르면 외부 앱 대신 WaveShare 안에서 바로 열린다. 갤럭시 탭 A6(안드로이드 5.1.1, API 22)까지 지원한다.
  - **사진 뷰어 (`ui/viewer/ImageViewerActivity`)**: 폴더의 사진을 옆으로 넘기며 보기(ViewPager2), 핀치·더블탭 확대(SubsamplingScaleImageView), GIF(Coil gif)·SVG(AndroidSVG), 아래 썸네일 띠, 슬라이드쇼, EXIF 정보, 회전·좌우/상하 반전·2048/1080px 줄이기·품질 80 압축 사본 저장, 나란히 비교, 배경화면 설정, 공유·다른 앱으로 열기. 편집 결과는 시스템 파일 선택기로 원하는 곳에 저장한다.
  - **텍스트 뷰어 (`TextViewerActivity`)**: UTF-8/CP949/EUC-KR 자동 감지와 인코딩 수동 전환, 2MB까지 2만 자씩 쪽 나누기, 찾기 강조, 글자 크기 10~28, 고정폭/세리프, 테마 4종, 줄 번호, Markdown(Markwon)·HTML·JSON 예쁘게·CSV/TSV 표 보기, TTS 읽어주기, 자동 스크롤, 이어보기, 북마크, 통계, 복사, 인쇄, 공유.
  - **HEX 뷰어 (`HexViewerActivity`)**: 16바이트 행(오프셋·HEX·ASCII), 1/2/4/8바이트 묶음, 16진수 오프셋 이동, HEX 바이트/글자 찾기, 8MB까지.
  - **PDF 뷰어 (`PdfViewerActivity`)**: 프레임워크 PdfRenderer 페이지 렌더 + 확대, 페이지 이동, PdfBox-Android 텍스트 찾기. 비밀번호 PDF는 안내 후 다른 앱으로 넘긴다.
  - **EPUB·오피스 (`BookViewerActivity`, `EpubReader`, `OfficeText`)**: EPUB 목차·챕터 이동, DOCX/XLSX/PPTX 글자 추출(순수 zip+정규식, POI 없음), 글자 크기·테마.
  - **미디어 (`MediaViewerActivity`, `PlaybackService`)**: Media3 1.8.0(API 22 지원 마지막 버전) ExoPlayer, 같은 폴더 재생목록, 배속 0.5~2×, 자막 트랙 선택, 화면비 3종, 이어보기(95% 넘으면 초기화), 음악은 MediaSessionService로 백그라운드 재생.
  - **폰트·APK·HTML (`FontViewerActivity`, `ApkInfoActivity`, `HtmlViewerActivity`)**: 폰트 샘플 문장 미리보기, APK 이름·패키지·버전·SDK·권한·아이콘, HTML은 파일 접근 막은 WebView로 보기.
  - 공용: `viewer/ViewerKind`(형식 분기), `ViewerSession`(같은 폴더 목록), `ViewerSource`(ZIP 엔트리·content URI 캐시 추출), `ViewerLauncher`. ZIP 안의 파일도 열린다.
  - 단위 테스트 26개 추가(전체 311개): ViewerKind·ImageSampling·TextChunker·HexDump·EpubReader·OfficeText.

## [0.20.3] - 2027-01-01
### Fixed
- **업데이트 시트 프로그레스바 표시 (`res/layout/sheet_update.xml`, `update/UpdateSheet`, `update/UpdateProgress`)**: 인앱 업데이트 중 진행률이 BusEta 수준으로 분명하게 보이지 않던 문제를 고쳤다.
  - 진행바와 `%` 숫자를 **한 줄에 나란히(바 왼쪽 · `%` 오른쪽)** 상태 줄 바로 위에 배치했다. 오션 블루(`ws_accent`) 바 · `ws_stroke` 트랙(10dp, 라운드 5dp), `%`는 `tabular-nums` + 최소폭 44dp 고정이라 숫자가 바뀌어도 바 길이가 흔들리지 않는다.
  - 다운로드 시작·전체 크기 미상·다운로드 후 설치 세션 준비(검증·설치 준비) 중에는 **인디터미네이트(회전) 바**를 계속 보여 준다. 기존에는 설치 준비 단계에서 바를 숨겨, 2.7MB APK가 순식간에 받아지는 동안만 잠깐 보이고 정작 기다리는 구간에는 아무 표시가 없었다.
  - 크기를 알 때는 `0..100%` 채움 + `42%` 숫자, `READY`·권한 안내·실패 상태에서는 바를 숨기고(상태 줄만) 높이가 흔들리지 않게 정리했다.
  - 순수 계산 `UpdateProgress.percentOf(read, total)`(0%·경계·100%·`read > total` 클램프·`total <= 0` → null(인디터미네이트)·Long 오버플로 방지)와 `UpdateProgressTest` 12개 추가.

## [0.20.2] - 2027-01-01
### Fixed
- **커스텀 팝업 2단 점프 수정 (`ui/DialogLayout`, `update/UpdateSheet`, `showMyQrSheet`)**: 업데이트 시트와 **내 QR 보기** 창이 `show()` 뒤(`setOnShowListener`)에 창 폭을 `화면폭 − 32dp`로 바꾸고 `requestApplyInsets()`를 호출해, 좁은 기본 폭으로 먼저 그려진 뒤 넓어지며 위로 툭 밀리는 2단 점프가 있었다.
  - 두 창 모두 `setContentView` 직후, `show()` **전에** 창 폭·`Gravity.CENTER`·투명 배경·하단 내비게이션 바 인셋 패딩을 한 번에 설정한다(`DialogLayout.prepareCenteredSheet`). 첫 프레임부터 최종 크기·위치다.
  - 폭 계산은 공용 순수 헬퍼 `DialogLayout.sheetWidthPx`(화면폭 − 좌우 16dp 여백, 최대 560dp(업데이트 시트)·420dp(내 QR) 상한, 0px=MATCH_PARENT가 되지 않도록 최소 1px)로 통일했다.
  - 하단 인셋은 `ViewCompat.getRootWindowInsets(activity.window.decorView)`의 `systemBars().bottom`을 미리 반영하고, 리스너는 이후 시스템 바가 바뀔 때(회전·제스처/3버튼 전환) 값이 다를 때만 `updatePadding`을 호출한다(`DialogLayout.applyBottomInsetPadding`).
  - 단위 테스트 `DialogLayoutTest` 10개 추가(폭 계산·상한·여백·말단 화면·패딩 계산, 전체 273개).

## [0.20.1] - 2027-01-01
### Added
- **업데이트 완료 알림 (`update/PackageReplacedReceiver`)**: 인앱 업데이트로 앱이 새 버전으로 바뀌면 시스템이 보내는 `ACTION_MY_PACKAGE_REPLACED`를 받아 **`WaveShare 업데이트 완료`** / **`새 버전(vX.Y.Z)이 설치됐어요. 탭해서 바로 열기`** 알림을 띄운다. 탭하면 `MainActivity`가 새 태스크로 열리며(`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP`, `FLAG_UPDATE_CURRENT` + API 23+ `FLAG_IMMUTABLE`), 알림은 자동으로 사라진다(`setAutoCancel`).
  - 전용 저소음 채널 `waveshare_update`(`IMPORTANCE_LOW`, API 26+)와 알림 ID `1003`을 쓰며, 리시버는 manifest에 `exported="false"`로 등록한다(시스템 방송 전용).
  - API 33+에서는 `POST_NOTIFICATIONS` 권한이 허용된 경우에만 알림을 띄우고, 미허용이면 조용히 건너뛴다. API 22~35 호환(`NewApi` 0건).
  - 순수 로직 `PackageReplacedLogic`(액션 일치·권한 게이트·PendingIntent 플래그·문구 선택)을 `PackageReplacedReceiverTest` 6개로 검증한다.
- **설치 세션 출처 표시 (`UpdateInstaller`)**: API 33+에서 `SessionParams.setPackageSource(PACKAGE_SOURCE_OTHER)`로 세션 출처를 기록한다(BusEta와 동일).

## [0.20.0] - 2027-01-01
### Added
- **QR 코드 페어링 (`pairing/`)**: `주변 공유` 패널에 **내 QR 보기**와 **QR 스캔 연결**을 추가했습니다.
  - 페어링 링크는 `waveshare://pair?v=1&ip=<ip>&port=<port>&name=<urlencoded>&t=<optional token>` 형식이고, 순수 로직 `QrPairingUri`가 엄격하게 검증합니다(다른 스킴·포트 `0`/`70000`/문자·빈 IP·호스트 이름·제어 문자·잘못된 `%` 인코딩·과도한 길이·중복 키 거부, 기존 `192.168.x.x:port`·`[fe80::...]:port` 주소 호환). IPv4/IPv6, 한글·공백·이모지 기기 이름이 퍼센트 인코딩으로 그대로 왕복합니다.
  - **내 QR 보기**: Ocean 톤 중앙 모달에 고대비 흑백 QR(`QrCodeBitmap`, 흰색 Quiet Zone 4모듈 포함이라 다크 모드에서도 스캔 가능) + 기기 이름 + `ip:port` + **주소 복사**. `주변 공유`가 꺼져 있거나 Wi-Fi가 없으면 안내합니다.
  - **QR 스캔 연결**: 누를 때만 `CAMERA` 권한을 요청하고(거절 시 **주소로 직접 연결**·**앱 설정** 안내), `QrScannerActivity`가 프레임워크 `Camera` 프리뷰 + `SurfaceView` + `PlanarYUVLuminanceSource` + `HybridBinarizer` + `MultiFormatReader`로 직접 디코딩합니다(API 22~35, Play 서비스 불필요). 연속 오토포커스, 플래시 토글, 화면 회전 시 프리뷰 방향 재설정, 둥근 스캔 프레임 오버레이, 1회 진동, WaveShare 페어링 코드가 아닐 때의 안내 배너를 포함합니다.
  - 스캔 결과는 기존 IP 직접 연결 파이프라인을 그대로 타며, 키 교환(ECDH P-256 + HKDF + AES-256-GCM)과 6자리 SAS 수락/거절은 변경 없이 그대로 거칩니다. QR의 기기 이름은 표시용 라벨로만 씁니다.
  - 의존성: `com.google.zxing:core:3.5.3`(순수 Java, API 14+). `CAMERA`·`VIBRATE` 권한과 `android.hardware.camera(.*)` `required=false` 특성 선언으로 카메라 없는 기기에서도 설치됩니다.
  - 단위 테스트 `QrPairingUriTest` 31개 추가(전체 257개). `lintDebug` 0 errors · `NewApi` 0건.
  - 코드 리뷰 9건 반영: `encode()`가 `MAX_URI_LENGTH`(512) 안에 들어가도록 기기 이름을 코드포인트 단위로 안전하게 잘라(이모지 40개도 `encode → parse == Valid`), 스캐너가 거절 사유별 문구를 보여 주고(업데이트 필요·포트 오류·너무 긴 코드 등, `QrMessages` 공용 매핑), 카메라 해제는 카메라 스레드 한 곳에서만 하도록 직렬화했으며(`stopCameraAndThreads`의 메인 스레드 800ms 대기 제거), 프리뷰 콜백 버퍼 2개를 재사용합니다. 미사용 `PairingTarget.token`·`fromQr` 필드와 `showMyQrSheet` 다이얼로그 누수도 정리했습니다.

## [0.7.0] - 2026-12-29
### Changed
- **Launcher icon**: Replaced vector icon with the new WaveShare wave-and-folder commercial icon across `mdpi`~`xxxhdpi` (`ic_launcher.png` / `ic_launcher_round.png`) and API 26+ adaptive icons (`ic_launcher_fg_art.png`).
- **Version bump**: `versionCode = 6`, `versionName = "0.7.0"`.

## [0.6.0] - 2026-12-29
### Added
- **PR #9 integration**: Custom WaveShare launcher icon (`mipmap-anydpi`/`v26`), dialog string extraction (`strings.xml`), unknown-size content URI temp-file fallback, and API 23+ `values-night-v23/themes.xml` cleanup.
- **Version bump**: `versionCode = 5`, `versionName = "0.6.0"`.
- Includes PR #5 (hardening), PR #6 (Material3 UI polish), PR #7 (first-run onboarding & tap-to-copy IP), PR #8 (dark-mode status bar & `Locale.US`), and PR #10 (simplified CI workflow).

## [Unreleased]
### Added
- **Split sort controls (Samsung My Files style)**: the file manager now separates the sort criterion from its direction. Right above the file list a sub-bar shows two independent controls split by a 1dp divider: `[sort icon] 날짜` opens a single-choice `정렬 기준` dialog (`날짜` / `크기` / `이름` / `형식`, current one checked) and the `↑ / ↓` button flips `오름차순 ↔ 내림차순` in one tap without resetting the chosen criterion. New pure `util/FileSort` (`SortKey` + `SortDirection` + `SortSelection`, `SortPreference` migration) keeps folders first, natural case-insensitive Korean-friendly name order, missing dates and extension-less files always last, and name-ascending tie-breaks. Preferences are saved independently (`files_sort_key` / `files_sort_direction`) with automatic migration from the legacy `files_sort` + `files_sort_asc`; the old combined sort button and the `보기 옵션` `오름차순 정렬` checkbox are removed. Covered by `FileSortTest` (25 tests).
- **Dedicated Settings screen (`SettingsActivity`)**:  the old settings AlertDialog is replaced by a full Ocean-styled screen (`activity_settings.xml` → back + `설정` title, grouped 22dp rounded cards with icon badges, chevrons and ripple rows):
  - **프로필 · 주변 공유** — `다른 사람에게 보일 이름` (shows the effective name + `직접 설정함` / `기본 기기명 사용 중 (기기모델)`; tapping opens an outlined input dialog with a 40-char counter, live preview of what nearby devices will see, and `기기명으로 되돌리기`), `백그라운드 수신` switch (drives the receiver service / sharing pref), `기본 저장 폴더` (SAF picker with persisted URI permission), and `모든 파일 접근 권한` with a live `허용됨` / `필요` status pill refreshed on resume.
  - **화면** — Light / Dark / System 3-pill theme selector (`시스템 · 라이트 · 다크`) applied immediately through `AppCompatDelegate.setDefaultNightMode`; `WaveShareApp` (new `Application` in the manifest) applies the saved theme in `onCreate` so the first frame has no flash.
  - **앱 정보 및 업데이트** — installed version, last update-check state, `업데이트 확인` pill reusing `UpdateCheck` / `UpdateSheet`, `사용 가이드 다시 보기` (shared `HelpDialog`), and `전송 기록 지우기` with a confirm dialog.
  - New `util/AppPreferences` is the single source of truth (legacy `device_alias` + `device_name` keys kept for compatibility); `effectiveDisplayName(customName, modelName)` trims/collapses whitespace, strips control & bidi-override characters and caps at 40 code points, falling back to `Build.MODEL` (`Android` last). The effective name now flows through UDP beacons, manual connect / PAIR_REQ handshakes, the receiver HELLO reply and the foreground notification; changing it while sharing is on re-announces the beacon immediately (`UdpDiscoveryEngine.requestAnnounce`) and MainActivity re-syncs name, folder label and sharing state on resume (`txtMyName` pill added to all three `activity_main` layouts). Covered by `AppPreferencesTest` (19 tests).
- **In-app update (hush-browser style)**: `update/UpdateCheck`, `update/UpdateDownload`, `update/UpdateSheet` + `sheet_update.xml` / `strings_update.xml`. On launch the app silently asks GitHub for `happybrown/waveshare`'s latest release at most once per 12h; Settings now shows `앱 업데이트` with the installed version and an `업데이트 확인` button that always checks right away (`최신 버전을 사용 중이에요` or the error). A newer release opens an Ocean-styled bottom sheet with version pill (`v현재 → v최신`), release date, scrollable release notes, `이 버전 건너뛰기` / `나중에` / `업데이트`. The signed `WaveShare-<version>-release.apk` downloads over HTTPS (GitHub host allowlist + redirect validation) into `cacheDir/updates` with live progress and cancel, is verified against the release's published SHA-256 (`asset.digest`, `.sha256` asset or notes) and the running app's signing key, then atomically renamed and handed to Android's package installer via FileProvider (`REQUEST_INSTALL_PACKAGES`, unknown-apps settings flow on Android 8+). Covered by `UpdateCheckTest` (16 tests).
- **Selection-mode UI (Samsung My Files style) & exact file metadata**:
  - Long-press enters selection mode: a floating pill header (`○ count … 취소`) replaces the app bar/search/chips, circular checkboxes appear on rows, and a floating pill action bar (`이동 · 복사 · 공유 · 삭제 · 더보기`) slides in above the list with the `+` FAB hidden. Normal browsing stays checkbox-free.
  - Rows now show the exact localized Korean timestamp (`12월 14일 오후 5:12`, or `2025년 4월 23일 오후 10:58` for other years; `날짜 정보 없음` when missing) and right-aligned metadata: direct child count (`5개`) for folders, exact size (`2.4 MB`, `842 KB`, `120 B`) for files. Grid cells gained the same subtitle and circular check indicator.
  - New pure `FileMetadataFormat` utility normalizes MediaStore seconds → millis (guard for already-ms values), resolves unknown content sizes via `OpenableColumns.SIZE` / `AssetFileDescriptor.length` (never a bogus `0 B`), counts folder children off the main thread (cached), and sets ZIP entry timestamps. Covered by `FileMetadataFormatTest` (10 tests).
  - Clipboard paste now works in `다운로드`/`문서` (raw filesystem) folders too, and ZIP compress/extract/restore-from-trash gained raw-filesystem support.
- **Wave 3 UI polish — segmented storage bar, recent-files card, breadcrumb chips & FAB**:
  - `내 저장소` card now shows a multi-color segmented breakdown bar (`SegmentedStorageBar`: Image blue · Video purple · Audio coral · Document amber · Other slate) with a colored-dot legend of counts, falling back to the used/total fill while counts are unknown.
  - New `최근 파일` quick-preview card on the home screen (up to 3 newest files with category badge, title, `크기 · 시간`) and a `전체 보기 ›` shortcut into the file manager; tapping a row opens the file immediately.
  - File manager path line upgraded to scrollable pill breadcrumb chips (`내 저장소 › Download › …`, tap any segment to jump back up) plus an Ocean-Blue floating action pill (`새 폴더`, `폴더 직접 열기`, `주변 기기로 보내기`), hidden while items are selected.
- **Wave 2 UI polish — flagship motion, counts & empty states**:
  - Smooth `AutoTransition` glide when toggling `주변 공유` on/off, pulsing live scan dot, and staggered rise-in for newly discovered peer cards.
  - Rounded `<ripple>` touch feedback (`bg_ripple_card/row/tile/pill`) on category tiles, quick-access tiles, file rows/grid cells and peer cards.
  - Real MediaStore category counts under the home category tiles (`128개`, or `—` until storage permission is granted) and a refined `내 저장소` hero card (pill % badge, tabular used GB, "전체 중 남음" line, 10dp Ocean track).
  - Custom Ocean vector empty-state spot illustrations (`ic_empty_folder`, `ic_empty_search`, `ic_empty_trash`, `ic_empty_radar`, `ic_empty_star`) wired into nearby peers and file-manager empty states.
  - Color-coded extension micro-tags (`PDF`, `ZIP`, `APK`, `MP3`, `HWP`…) with tabular metadata and friendly relative dates (`2.4 MB · 오늘`) on file rows; circular favorite star badge in grid view; device avatar with live dot and status line on peer cards; file-manager title bar with item count and hairline divider.
  - Dark-mode palette contrast audit (`values-night/colors.xml`).

### Changed
- **Launcher icon**: adaptive icon (Wi-Fi mark on the primary color) replaces the `@android:drawable/ic_menu_share` placeholder; a legacy vector covers API 22~25.
- **Dialog strings** (IP connect, peer picker, incoming pair request, settings, exit) moved into `strings.xml`.

### Fixed
- **Missing documents in `다운로드` / `문서` on Android 11+ (scoped storage)**: `READ_MEDIA_*` never exposes non-media files (PDF, HWP, HWPX, DOCX, XLSX, PPTX, TXT, ZIP, APK) written by other apps. Added `MANAGE_EXTERNAL_STORAGE` (`AllFilesAccess` helper, `FileProvider` + `res/xml/file_paths.xml` for safe sharing of raw files), direct filesystem listing for `다운로드` (files + subfolders), recursive document scan of `Download/`, `Documents/` and top-level user folders (depth 4 / 1,500 files cap, `Android/` and hidden folders skipped), MediaStore + filesystem merge for `최근`, and real category counts on the home screen. Without the permission a calm inline banner offers `설정에서 허용` / `폴더 직접 고르기`, and lists refresh automatically in `onResume`.
- **Version from tag / gradle.properties**: `appVersion` lives in `gradle.properties` as the local default; the release workflow reads the `vX.Y.Z` tag and passes `-PappVersion=X.Y.Z`, and `versionCode` is derived from it (`major*10000 + minor*100 + patch`, so `0.7.0` → `700`). APK filename uses the same version.
- **APK filename version mismatch**: the APK filename now derives from `versionName` (single `appVersionName` value), so releases no longer ship as `WaveShare-0.6.9-release.apk` while the app reports `0.7.0`.
- **Unknown-size content URIs**: when `OpenableColumns.SIZE` is null, the stream is staged to cache to learn its real length instead of declaring size 0 (which made the receiver reject chunks as oversized).
- **Dark-mode status-bar icons**: Split `Base.Theme.WaveShare` from `Theme.WaveShare` and override `android:windowLightStatusBar=false` in `values-night/themes.xml` so status-bar icons stay legible in night mode.
- **Locale-safe number formatting**: Use `String.format(Locale.US, ...)` for transfer speed and file size in `MainActivity`.
## [0.4.0-m4] - 2026-12-29
### Added
- **Transfer History (`TransferHistoryStore`, `TransferHistoryCodec`)**: Persistent last-50 send/receive history in `SharedPreferences` shown on both phone & tablet UI with a clear button.
- **One-tap Clipboard Send**: Sends current clipboard text as a UTF-8 `.txt` file through the same encrypted TCP transfer pipeline.
- **Partial `.part.meta` Prefix Verification**: Validates the SHA-256 of existing partial `.part` bytes against its sidecar metadata before resuming; corrupted/unverified partials restart cleanly from offset 0.

## [0.3.0-m3] - 2026-12-29
### Added
- **Manual IP Direct Connect (`NetworkUtils`, `MainActivity`)**: Displays the device's local LAN IPv4 address and adds an **IP로 직접 연결** dialog (remembers last IP) so transfers work even on AP-isolated routers where UDP broadcast is blocked.
- **Material 3 Linear Progress Bar**: Real-time `LinearProgressIndicator` on both phone 1-pane and tablet (`sw600dp`) 2-pane layouts.
- **Working Share-Sheet File Queue**: Sharing files via `ACTION_SEND` / `ACTION_SEND_MULTIPLE` now queues URIs directly and lets you send them to a selected peer or manual IP.

## [0.2.0-m2] - 2026-12-29
### Added
- **Encrypted TCP Transfer Engine (`TransferProtocol`, `TransferServer`)**: ECDH P-256 `HELLO` → HKDF-SHA256 → AES-256-GCM AEAD stream + 6-digit SAS pairing handshake.
- **Resume & Integrity**: `.part` temporary streaming write, resume offset negotiation, SHA-256 verification, atomic rename commit, collision auto-rename (`name (1).ext`).
- **Foreground Transfer Service (`TransferForegroundService`)**: `dataSync` foreground service with `WifiLock` (`FULL_LOW_LATENCY` / `FULL_HIGH_PERF`) + `PARTIAL_WAKE_LOCK` + live progress notification.
- **Interactive UI (`MainActivity`)**: Peer picker → multi-file send, incoming pair Accept/Reject dialog with 6-digit SAS code & dangerous-file (`.apk`) warning, runtime `POST_NOTIFICATIONS` request on API 33+.
- **Loopback JUnit Tests (`TransferLoopbackTest`)**: End-to-end encrypted multi-chunk file transfer verification and rejected-pairing safety test.

## [0.1.0-m1] - 2026-12-29
### Added
- Initial Android project scaffold (`minSdk 22 / targetSdk 35`, Kotlin + Material 3 XML, phone 1-pane & tablet `sw600dp` 2-pane).
- Core security & framing: `LanCrypto.kt`, `FrameCodec.kt`, `UdpDiscoveryEngine.kt`, `StorageAdapter.kt`, `DeviceTier.kt`, `CoreProtocolTest.kt`.
- GitHub Actions CI & Release workflow (`.github/workflows/android-build.yml`).
