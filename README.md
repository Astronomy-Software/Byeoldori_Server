# 🔭 Byeoldori Server (별도리 서버)

![Kotlin](https://img.shields.io/badge/Kotlin-1.9.25-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)
![Spring Boot](https://img.shields.io/badge/SpringBoot-3.4.3-6DB33F?style=for-the-badge&logo=springboot&logoColor=white)
![Java](https://img.shields.io/badge/Java-21-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white)
![MySQL](https://img.shields.io/badge/MySQL-8.4-4479A1?style=for-the-badge&logo=mysql&logoColor=white)
![MongoDB](https://img.shields.io/badge/MongoDB-8.0-47A248?style=for-the-badge&logo=mongodb&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-Cache-DC382D?style=for-the-badge&logo=redis&logoColor=white)

## 📖 Project Overview
**Byeoldori(별도리)**는 사용자가 체계적이고 신뢰할 수 있는 천문학 정보를 쉽게 접할 수 있도록 설계되었으며, 마스코트 캐릭터가 진행하는 학습과 관측을 결합한 흥미로운 프로그램을 통해 천체 관측 경험이 없는 사용자들이 관측에 대한 두려움을 극복하고 천문학에 쉽게 입문할 수 있도록 돕는 것이 주요 목적입니다.

본 리포지토리는 Byeoldori 서비스의 **Backend Server**로, 안정적인 데이터 처리와 정확한 정보 제공을 목표로 합니다.

### 🌟 Key Features
- **🔑 인증/인가**: JWT(Access/Refresh) 기반 인증, Google·카카오·네이버 소셜 로그인, 이메일 인증
- **☁️ 기상 예보**: 기상청 API 연동, WebFlux 기반 비동기 데이터 처리, Quartz Scheduler를 이용한 주기적 예보 업데이트
- **🌙 천문 계산**: Apache Commons Math3를 활용한 달의 위상, 고도 및 관측 적합도 알고리즘 구현
- **👥 커뮤니티**: 게시글 작성, 댓글, 좋아요, 이미지 업로드(Local/S3 확장 가능)
- **📅 캘린더**: 개인별 관측 일정 관리 및 사진 기록

---

## 🛠 Tech Stack

| Category | Technology |
| --- | --- |
| **Language** | Kotlin (JDK 21) |
| **Framework** | Spring Boot 3.4.3 |
| **Database** | MySQL 8.4 (RDBMS, Flyway), MongoDB 8.0 (교육 프로그램), Redis (Cache) |
| **ORM / Data** | Spring Data JPA, Spring Data MongoDB |
| **Async / Reactive** | Spring WebFlux, Project Reactor, Quartz Scheduler |
| **API Docs** | SpringDoc OpenAPI (Swagger) |
| **Testing** | JUnit 5, Mockito, Testcontainers |

---

## 🚀 Getting Started

로컬 개발 환경에서 프로젝트를 실행하는 방법입니다.

### Prerequisites
* **Java 21** 이상
* **MySQL** (Port 3306)
* **MongoDB** (Port 27017)
* **Redis** (선택 사항, 미구동 시 관련 기능 제한될 수 있음)

### 1. Environment Setup (`application.yml` or Environment Variables)
프로젝트 실행을 위해 환경 변수 설정이 필요합니다. IntelliJ의 'Edit Configurations' 또는 OS 환경 변수로 등록하세요.

| 변수명 | 설명 | 예시 값 |
| --- | --- | --- |
| `SPRING_DATASOURCE_URL` | MySQL 접속 주소 | `jdbc:mysql://localhost:3306/byeoldori` |
| `SPRING_DATASOURCE_USERNAME` | MySQL 계정 | `root` |
| `SPRING_DATASOURCE_PASSWORD` | MySQL 비밀번호 | `password` |
| `SPRING_DATA_MONGODB_HOST` | MongoDB 호스트 | `localhost` |
| `WEATHER_API_KEY` | 기상청 API 인증키 | `Decoding된_공공데이터_키` |
| `WEATHER_API_URL` | 기상청 API URL | `http://apis.data.go.kr/...` |
| `JWT_SECRET` | JWT 서명용 비밀키 | `임의의_긴_문자열(Base64)` |
| `GOOGLE_CLIENT_ID` | 구글 OAuth 클라이언트 ID | `...apps.googleusercontent.com` |
| `GOOGLE_CLIENT_SECRET` | 구글 OAuth 클라이언트 시크릿 | `...` |
| `MAIL_USERNAME` | SMTP 발송 이메일 | `example@gmail.com` |
| `MAIL_PASSWORD` | SMTP 앱 비밀번호 | `abcd 1234 ...` |

---

## 🗄 운영 데이터 백업과 복원

운영 VM 에서는 `scripts/backup.sh` 가 매일 03:30(KST) cron 으로 돈다. cron 항목은 배포 때 `scripts/install-backup-cron.sh` 가 설치·갱신한다.

- 대상: MySQL `byeoldori` 전체 덤프, MongoDB 전체(`mongodump --archive --gzip`), 업로드 파일(`uploads` 볼륨)
- 위치: `~/byeoldori-backups/<YYYYMMDD-HHMMSS>/` (기본 7일 보관), 실행 로그는 `~/byeoldori-backups/backup.log`
- 실패하면 Discord(Grafana 알림과 같은 웹훅)로 알린다.
- 백업이 아예 돌지 않는 경우(cron 항목 누락·cron 데몬 정지)는 `scripts/check-backup-freshness.sh` 가 잡는다. 매일 10:00(KST) `backup-check.yml` 이 VM 에 접속해 돌리고, 배포 때도 돌려 26시간 안에 완성 백업이 없으면 Discord 로 알린다(배포는 실패로 만들지 않고 경고만).
- 로컬 백업은 같은 부트볼륨에 있어서 VM 을 통째로 잃으면 함께 사라진다. VM 밖 보관은 `~/.byeoldori-backup.env` 에 `BACKUP_OCI_BUCKET=<버킷>` 을 두고 VM 에 oci CLI 를 설정하면 켜진다(버킷 수명주기 규칙으로 보존 기간 관리). OCI 콘솔의 부트볼륨 백업 정책도 함께 켜 둔다.
  - 운영(2026-11-09~): 버킷 `byeoldori-backup`(춘천, 비공개), VM 인스턴스 주체 인증(`OCI_CLI_AUTH=instance_principal`, 키 파일 없음, 이 버킷에 객체 생성·조회만), 30일 뒤 자동 삭제, 7일 보존 규칙(삭제·덮어쓰기 금지). 2026-11-19 복원 연습: 원격 객체 MD5 = VM 파일 MD5, 임시 컨테이너에 MySQL·MongoDB·업로드 복원 정상.

- 디스크 사용률(이번 백업 예상 크기 포함)이 `BACKUP_MAX_DISK_PCT`(기본 90%) 이상이면 보관 기간이 지난 백업부터 지우고 다시 잰다. 그래도 모자라면 실패로 알린다. 가장 최근 완성 백업 하나는 보관 기간이 지나도 남긴다.

복원(VM 에서, 대상 폴더로 이동한 뒤). 복원 중에 앱이 쓰거나 Flyway 가 돌지 않도록 앱부터 내린다.

```bash
sha256sum -c SHA256SUMS
docker stop -t 35 app-blue app-green 2>/dev/null || true
# MySQL — 덤프에 DROP DATABASE/CREATE DATABASE/USE 가 들어 있어 byeoldori 를 통째로 지우고 다시 만든다
# (백업 뒤에 생긴 테이블도 지워져 flyway_schema_history 와 어긋나지 않는다).
# 예전 backup.sh 로 만든 덤프에는 DROP DATABASE 가 없다. 아래 확인에서 0 이 나오면 먼저 직접 지운다:
#   gunzip -c mysql-byeoldori.sql.gz | grep -c 'DROP DATABASE'   (mysqldump 는 /*!40000 DROP DATABASE ...*/ 형태로 쓴다)
#   docker exec mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -e "DROP DATABASE byeoldori"'
gunzip -c mysql-byeoldori.sql.gz | docker exec -i mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot'
# MongoDB — --drop 은 백업에 있는 컬렉션을 지우고 다시 넣는다
docker exec -i mongodb sh -c 'exec mongorestore --username "$MONGO_INITDB_ROOT_USERNAME" --password "$MONGO_INITDB_ROOT_PASSWORD" --authenticationDatabase admin --archive --gzip --drop' < mongo.archive.gz
# 업로드 파일
VOL=$(docker volume ls -q --filter label=com.docker.compose.volume=uploads | head -1)
docker run --rm -i --user 0 --entrypoint tar -v "$VOL":/data/uploads byeoldori-server:local -xzf - -C /data/uploads < uploads.tar.gz
# 서비스 중이던 색을 다시 올린다. active 파일은 전환 실패 때 어긋날 수 있으므로 deploy-bluegreen.sh 처럼
# nginx upstream 포트로 정한다(8080=blue, 8081=green)
PORT=$(grep -o '127.0.0.1:[0-9]*' /etc/nginx/conf.d/byeoldori-upstream.conf | head -1 | cut -d: -f2)
[ "$PORT" = 8081 ] && docker start app-green || docker start app-blue
```

## ↩️ 앱 되돌리기

배포(`deploy-bluegreen.sh`)는 새 이미지를 만들기 전에, 서비스 중이던 이미지에 `byeoldori-server:previous` 와 `byeoldori-server:prev-<UTC 시각>` 태그를 남긴다(`prev-*` 는 최근 2개만 둔다).

VM 에서(배포 폴더):

```bash
# 이전 이미지로 대기 색을 띄워 health 만 확인하고 다시 내린다(트래픽은 그대로)
bash scripts/rollback-previous.sh check
# 이전 이미지로 대기 색을 띄우고 nginx 를 그쪽으로 바꾼 뒤 지금 색을 내린다
bash scripts/rollback-previous.sh switch
# 더 이전 것: docker images byeoldori-server 로 prev-* 태그를 보고
bash scripts/rollback-previous.sh switch prev-20261202050000
```

- 이전 이미지가 없으면(이 기능이 들어가기 전 배포, 첫 배포 등) 아무것도 바꾸지 않고 멈춘다. 그때는 문제 커밋을 revert 해 main 에 병합한다(자동 배포, 약 7분).
- 새 버전이 DB 마이그레이션(Flyway)을 적용한 뒤에는 이전 버전이 기동하지 못할 수 있다. 그러면 health 에서 멈추고 지금 색을 그대로 둔다.
- 배포와 같은 잠금(`/tmp/byeoldori-deploy.lock`)을 잡으므로 배포 중에는 실행되지 않는다.
- 되돌린 뒤 다음 배포는 평소처럼 새 버전을 빌드해 전환한다.

## ⬆️ DB 메이저 업그레이드 (MySQL 8.0 → 8.4 LTS, MongoDB 6.0 → 8.0)

8.0·6.0 은 지원 종료(EOL)라 올린다. `scripts/db-upgrade.sh` 로 VM 에서 단계별로 한다(자동 실행 아님). 2026-11-19 운영 백업 사본으로 검증: MySQL 8.0 볼륨을 8.4 로 그대로 띄워 행 수·Flyway V8·앱 계정(native) 로그인 유지, MongoDB 8.0 에 덤프 복원 시 문서 수 일치.

- MySQL: 8.4 는 8.0 데이터 디렉터리를 제자리에서 올린다. 단 8.0 의 `--default-authentication-plugin` 옵션이 8.4 에서 없어져 그대로면 `unknown variable` 로 기동하지 못한다 → compose 를 `--mysql-native-password=ON` 으로 바꿨다(기존 계정이 mysql_native_password). **8.4 → 8.0 제자리 되돌리기는 안 된다**(되돌릴 때는 8.0 새 볼륨에 백업 복원).
- MongoDB: 8.0 은 6.0 데이터 디렉터리를 바로 못 읽는다(7.0 을 거쳐야 함). 데이터가 작아 새 볼륨 `mongo_data_v8` 에 덤프·복원하고 compose 가 새 볼륨을 보게 했다. 옛 볼륨 `mongo_data` 는 남는다.
- 배포는 매번 `up -d mongo` 를 하므로, 새 볼륨이 준비되기 전에는 배포가 mongo 를 건드리지 않는다(`db-upgrade.sh mongo-ready`, Discord 경고).

순서(VM, 배포 디렉터리에서):

1. 조용한 시간에 `bash scripts/backup.sh` (직전 백업)
2. **머지 전** `bash scripts/db-upgrade.sh prepare-mongo` → 6.0 덤프를 새 볼륨에 8.0 으로 복원하고 컬렉션별 문서 수 비교
3. 업그레이드 PR 머지 → 배포가 mongodb 를 8.0 + 새 볼륨으로 다시 만든다(수 초)
4. `bash scripts/db-upgrade.sh upgrade-mysql` → 직전 백업(1시간 안·체크섬) 확인 후 mysql 을 8.4 로 다시 만들고 불용어 OFF·행 수 비교(앱은 1분 안쪽 DB 연결이 끊겼다 다시 붙음)
5. `bash scripts/db-upgrade.sh verify`, `curl -s https://api.byeoldori.com/actuator/health/warm`

되돌리기: MongoDB 는 compose 를 `mongo:6.0` + `mongo_data` 로 되돌려 배포. MySQL 은 `mysql:8.0` 새 볼륨을 만들고 1번 백업을 복원(위 "복원" 절차).

## 🔎 커뮤니티 검색 FULLTEXT 불용어 설정 (V8)

제목·본문 검색은 ngram 파서 FULLTEXT 인덱스를 쓴다. ngram 파서는 불용어를 **포함한** 토큰을 색인에서 빼는데, MySQL 기본 불용어 목록에 `a`·`i`·`on`·`or` 등이 있어 `Orion`·`Mira`·`Iris` 같은 영문 제목은 검색 결과가 항상 0건이었다. 그래서 불용어 사용(`innodb_ft_enable_stopword`)을 끄고 V8 마이그레이션이 인덱스를 다시 만든다.

- 이 값은 **GLOBAL** 이어야 하고(세션 값만 바꾸면 효과 없음, 2026-10-23 백업 복원본에서 확인), **V8 이 돌기 전에** 꺼져 있어야 한다. 켜진 채로 V8 이 돌면 재색인 결과가 이전과 같고 V8 은 다시 돌지 않는다.
- 배포는 mysql 컨테이너를 다시 만들지 않는다(`deploy-bluegreen.sh` 는 app 만 `--no-deps` 로 기동). 그래서 `docker-compose.oci.yml` 의 `--innodb-ft-enable-stopword=0` 만으로는 실행 중인 DB 에 반영되지 않는다.
- 대신 배포(`deploy.yml`)가 새 앱 기동 전에 `scripts/ensure-mysql-ft-stopword-off.sh` 를 돌려 `SET PERSIST innodb_ft_enable_stopword = OFF` 를 넣는다. DB 재시작·중단이 없고, 값은 데이터 볼륨(`mysqld-auto.cnf`)에 저장돼 재시작 후에도 유지된다. 이미 OFF 면 아무것도 하지 않는다. 설정에 실패하면 새 색을 만들기 전에 배포를 중단한다(기존 색 유지).

배포 순서(자동, 확인용):

1. `ensure-mysql-ft-stopword-off.sh` → `[ft-stopword] OFF 확인` 또는 `이미 OFF`
2. 새 색 기동 → Flyway V7(탈퇴 계정 개인 데이터 정리)·V8(인덱스 추가·FULLTEXT 재색인)
3. V8 은 `community` 의 FULLTEXT 인덱스를 지웠다 다시 만든다. 그 몇 초 동안 구 색의 키워드 검색이 실패(500)할 수 있고, 인덱스를 만드는 동안 글쓰기가 잠깐 대기할 수 있다. 글 수가 적어 짧게 끝난다.

배포 뒤 확인(VM):

```bash
docker exec mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -e "SELECT @@GLOBAL.innodb_ft_enable_stopword"'   # 0
docker exec mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot byeoldori -e "SELECT version, success FROM flyway_schema_history WHERE version IN (\"7\",\"8\")"'
```

mysql 컨테이너를 새로 만들 일이 생기면(`docker compose -f docker-compose.oci.yml up -d mysql` 등, DB 가 잠깐 내려간다) compose 의 `--innodb-ft-enable-stopword=0` 이 같은 값을 준다. V8 배포 뒤 어떤 이유로든 값이 다시 켜진 상태에서 인덱스를 만들었다면, 끈 뒤 V8 의 FULLTEXT DROP/ADD 네 문장을 V8 에 적힌 순서 그대로(DROP 두 개를 먼저, 그다음 ADD 두 개) 직접 다시 실행한다. 불용어 상태는 테이블 단위로 남아 FULLTEXT 인덱스가 하나라도 남아 있으면 초기화되지 않으므로, DROP 과 ADD 를 번갈아 실행하면 효과가 없다.
