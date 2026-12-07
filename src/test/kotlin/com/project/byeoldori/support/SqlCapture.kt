package com.project.byeoldori.support

import org.hibernate.resource.jdbc.spi.StatementInspector
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 테스트용 Hibernate StatementInspector. 실제로 DB 에 보낸 SQL 을 순서대로 모은다.
 * @DataJpaTest(properties = [SqlCapture.PROPERTY]) 로 켜고, 확인할 구간 앞에서 clear() 한다.
 */
class SqlCapture : StatementInspector {
    override fun inspect(sql: String): String {
        statements.add(sql)
        return sql
    }

    companion object {
        const val PROPERTY = "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.project.byeoldori.support.SqlCapture"

        private val statements = CopyOnWriteArrayList<String>()

        fun clear() = statements.clear()

        fun selects(): List<String> = statements.filter { it.trimStart().startsWith("select", ignoreCase = true) }

        fun all(): List<String> = statements.toList()
    }
}
