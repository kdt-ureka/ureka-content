package com.ureka.content

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

/**
 * Codex 검토(2026-11-09): V14의 소유권 이전·역할 생성(GRANT→ALTER OWNER TO→REVOKE)이 슈퍼유저가
 * 아니라 CREATEROLE만 있는 계정에서도 끝까지 동작하는지 확인한다. CN/DB 배포 계정이 실제로 이런
 * 모양이다(V12 주석의 CREATEROLE 요구와 같음).
 *
 * pgvector는 신뢰(trusted) 확장이 아니라서 설치 자체는 슈퍼유저 권한이 필요하다(control 파일에
 * trusted=true가 없음, 직접 확인). RDS는 rds_superuser에게 허용목록으로 열어주는 별도 경로를 쓴다.
 * 로컬에서는 그 경로를 흉내낼 수 없어 "사전 승인된 확장" 상태(슈퍼유저가 미리 설치)를 만들어 두고
 * V1~V15 전체를 비슈퍼유저 계정으로 돌린다. `CREATE EXTENSION IF NOT EXISTS`는 이미 설치돼 있으면
 * 권한 검사 없이 건너뛴다(직접 확인: 비신뢰 확장이라도 이미 있으면 비슈퍼유저가 실행해도 통과).
 */
class NonSuperuserMigrationTest {
    private val url = "jdbc:postgresql://127.0.0.1:54329"
    private fun source(database: String, user: String = "postgres", password: String = "") = DriverManagerDataSource("$url/$database", user, password)
    private val admin = JdbcTemplate(source("ureka_content_test"))

    private val temporary = "ureka_content_nonsuperuser_test"
    private val migrator = "${temporary}_migrator"
    private val migratorPassword = "test-only-pw"

    private val createdRoleSuffixes = listOf("_migrator", "_ingest_writer", "_rag_search_definer", "_recommend_search")

    /**
     * 역할은 DB 클러스터 전역이라 DROP DATABASE로 같이 지워지지 않는다. migrator만 지우고 이
     * migration이 만든 나머지 역할(ingest_writer 등)을 남겨두면, 다음 실행의 새 migrator는 그
     * 역할을 만든 적이 없어 ADMIN OPTION이 없다 — V14의 GRANT ... WITH SET TRUE가 실패한다.
     * 매번 전부 지워 "처음 실행"과 같은 상태로 되돌린다.
     */
    @AfterEach
    fun cleanup() {
        admin.execute("drop database if exists $temporary with (force)")
        for (suffix in createdRoleSuffixes) admin.execute("drop role if exists \"$temporary$suffix\"")
    }

    @Test
    fun `슈퍼유저가 아닌 CREATEROLE 계정으로 V1부터 V15까지 마이그레이션이 끝까지 성공한다`() {
        cleanup()
        admin.execute("create database $temporary")
        admin.execute("create role \"$migrator\" login createrole password '$migratorPassword'")
        admin.execute("alter database $temporary owner to \"$migrator\"")

        // vector 확장만 슈퍼유저로 미리 설치한다. 설치 뒤 스키마 소유권은 바로 migrator에게 돌려줘서
        // Flyway의 나머지 CREATE TABLE/FUNCTION 등이 막히지 않게 한다.
        val asSuperuser = JdbcTemplate(source(temporary))
        asSuperuser.execute("create schema if not exists catalog")
        asSuperuser.execute("create extension if not exists vector schema catalog")
        asSuperuser.execute("alter schema catalog owner to \"$migrator\"")

        val migratorDataSource = DriverManagerDataSource("$url/$temporary", migrator, migratorPassword)
        val result = runCatching {
            Flyway.configure().dataSource(migratorDataSource).schemas("catalog").createSchemas(true).load().migrate()
        }
        assertTrue(result.isSuccess, "비슈퍼유저 마이그레이션이 실패했습니다: ${result.exceptionOrNull()}")
        assertTrue(result.getOrNull()!!.migrationsExecuted > 0, "실행된 migration이 없습니다")

        // 함수가 최소권한 전용 소유자에게 넘어갔는지, caller 역할이 EXECUTE를 받았는지 비슈퍼유저 경로로도 확인한다.
        // V28: 검색 함수 v3도 같은 순서로 소유권을 옮기므로 같이 확인한다.
        for (function in listOf("search_contents_v1", "search_contents_v3")) {
            val owner = asSuperuser.queryForObject(
                "select r.rolname from pg_proc p join pg_namespace n on n.oid = p.pronamespace join pg_roles r on r.oid = p.proowner " +
                    "where n.nspname = 'rag' and p.proname = '$function'",
                String::class.java,
            )
            assertEquals("${temporary}_rag_search_definer", owner, function)

            val callerExecuteCount = asSuperuser.queryForObject(
                "select count(*) from pg_proc p cross join lateral aclexplode(p.proacl) a " +
                    "join pg_roles r on r.oid = a.grantee " +
                    "where p.proname = '$function' and r.rolname = '${temporary}_recommend_search' and a.privilege_type = 'EXECUTE'",
                Int::class.java,
            )
            assertEquals(1, callerExecuteCount, "recommend_search 역할이 $function 의 EXECUTE를 받지 못했습니다")
        }

        // 남는 권한 확인(PR 문서화 대상): 역할을 만든 migrator는 PostgreSQL 16+ 규칙상 생성 시점에
        // 받은 ADMIN OPTION 행 하나만 남아야 한다. V14가 소유권 이전에 쓴 임시 SET 멤버십(INHERIT
        // 없이)은 모두 회수돼 추가 행이 남지 않아야 한다.
        for (roleSuffix in listOf("_ingest_writer", "_rag_search_definer", "_recommend_search")) {
            val role = temporary + roleSuffix
            val rows = asSuperuser.queryForList(
                "select admin_option, inherit_option, set_option from pg_auth_members where roleid = ?::regrole and member = ?::regrole",
                role, migrator,
            )
            assertEquals(1, rows.size, "역할 $role 의 pg_auth_members 행 수가 예상과 다릅니다: $rows")
            assertEquals(true, rows[0]["admin_option"], "역할 $role 생성자 ADMIN OPTION이 없습니다(PostgreSQL 16+ 생성 규칙)")
            assertEquals(false, rows[0]["inherit_option"], "역할 $role 에 회수되지 않은 INHERIT 멤버십이 남아 있습니다")
            assertEquals(false, rows[0]["set_option"], "역할 $role 에 회수되지 않은 SET 멤버십이 남아 있습니다")
        }

        // definer 역할 자체는 스키마 CREATE가 남아 있으면 안 된다(이전에만 잠깐 필요했던 권한).
        val definerHasCreateOnRag = asSuperuser.queryForObject(
            "select has_schema_privilege(?, 'rag', 'CREATE')",
            Boolean::class.java,
            "${temporary}_rag_search_definer",
        )!!
        assertTrue(!definerHasCreateOnRag, "definer 역할에 rag 스키마 CREATE가 남아 있습니다")
    }
}
