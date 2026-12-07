package com.project.byeoldori.education.program.service

import com.project.byeoldori.education.program.domain.EducationProgram
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update

/**
 * @Version 을 넣기 전에 저장된 교육 프로그램 문서는 version 이 없다(null). 그대로 save() 하면 Spring Data 가 새 문서로 보고
 * insert 해 _id 중복으로 실패하므로, 읽어 둔 문서를 저장하기 직전에 DB 에 값이 없을 때만 0 으로 채운다.
 * 그사이 다른 요청이 먼저 고쳤으면 이어지는 save() 가 version 불일치(OptimisticLockingFailureException)로 끝난다.
 * 고치는 경로(EducationProgramService)와 기동 시 데이터 이관(LegacyEducationMigration)이 함께 쓴다.
 */
internal fun initializeMissingVersion(mongoTemplate: MongoTemplate, p: EducationProgram) {
    if (p.version != null) return
    val id = p.id ?: return  // 새 문서는 insert 가 0 으로 시작한다
    mongoTemplate.updateFirst(
        Query(Criteria.where("_id").`is`(id).and("version").`is`(null)),
        Update().set("version", 0L),
        EducationProgram::class.java
    )
    p.version = 0L
}
