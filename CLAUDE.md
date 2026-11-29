# 별도리 Server - Claude 규칙

## 프로젝트 개요

- **프로젝트**: 별도리(Byeoldori) 천체 관측 교육 서비스 백엔드 서버 (운영 중: `api.byeoldori.com`)
- **기술 스택**: Kotlin 1.9, Spring Boot 3.4.3, JDK 21
- **저장소**: MySQL 8.4(JPA + Flyway, `src/main/resources/db/migration`), MongoDB 8.0(교육 프로그램), Redis 7
- **루트 패키지**: `com.project.byeoldori`
- **아키텍처**: 레이어드 아키텍처 (controller / service / repository / entity / dto)

## 패키지 구조

```
com.project.byeoldori
├── admin           # 관리자
├── calendar        # 관측 캘린더
├── common          # 공통 (exception, jpa, logging, web)
├── community       # 커뮤니티 (post, comment, like)
├── config          # 전역 설정
├── education       # 교육 프로그램 (MongoDB)
├── forecast        # 기상 예보 (기상청 API 수집 스케줄러)
├── notification    # 알림
├── observationsites # 관측지
├── security        # 인증/인가 (JWT, OAuth2)
├── star            # 천문 계산 (달 위상, 관측 적합도)
└── user            # 사용자
```

## 브랜치 전략

- `main`: 운영 배포용 — 직접 커밋·push 금지. **`main` 에 머지되면 곧바로 운영에 배포된다**(`.github/workflows/deploy.yml`, `*.md`·`docs/**` 만 바뀐 경우 제외).
- 작업은 `feature/기능명`, `fix/내용`, `chore/내용`, `docs/내용` 브랜치에서 하고 `main` 으로 PR 을 보낸다. (`develop` 브랜치는 쓰지 않는다.)
- PR 에서는 CI(`ci.yml`)가 테스트를 돌리고, 배포 전에도 같은 테스트가 한 번 더 돈다.

## 운영 환경

- 오라클 클라우드 arm64 VM 한 대에서 Docker Compose 로 운영한다. 배포는 블루/그린(`deploy-bluegreen.sh`, `docker-compose.bluegreen.yml`)이고 VM 에서 소스를 직접 빌드한다.
- 모니터링: Prometheus, Grafana, Loki, Alloy (`docker-compose.monitoring.yml`, `monitoring/`).
- 외부 감시: `uptime.yml`(15분마다 API·웹 확인), `backup-check.yml`(백업 최신 여부). 실패하면 Discord 로 알린다.
- 운영 스크립트는 `scripts/` 에 있고 테스트는 `scripts/tests/` 에 있다. 스크립트를 고치면 테스트도 같이 고친다.

## 작업 규칙

- 새 작업은 반드시 별도 브랜치에서 시작한다.
- `main` 브랜치에 직접 push하지 않는다.
- 머지와 배포는 사용자 승인 후에 한다(드래프트 PR 까지만 자율로 진행).
- 코드 수정 전 반드시 해당 파일을 먼저 읽는다.
- 새 도메인 추가 시 기존 패키지 구조(controller/service/repository/entity/dto)를 따른다.
- DB 스키마 변경은 새 Flyway 마이그레이션 파일(`V{n}__설명.sql`)로만 한다. 이미 배포된 마이그레이션은 고치지 않는다.
- 응답 스키마를 바꾸면 웹(`Byeoldori_Web`)과 앱(`Byeoldori_App`)에 영향이 있는지 확인한다.
- `git push --force`, `git reset --hard` 등 파괴적인 명령은 명시적 요청 없이 실행하지 않는다.
- JWT, OAuth2 등 보안 관련 코드 수정 시 반드시 사용자에게 먼저 알린다.
