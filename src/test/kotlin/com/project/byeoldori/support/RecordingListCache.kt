package com.project.byeoldori.support

import com.fasterxml.jackson.core.type.TypeReference
import com.project.byeoldori.common.cache.PublicListCache

/** 조회·무효화 호출을 기록하고 늘 loader 를 부르는 공개 목록 캐시(테스트용) */
class RecordingListCache : PublicListCache {
    val lookups = mutableListOf<Pair<String, String>>()
    val invalidated = mutableListOf<String>()

    override fun <T : Any> getOrLoad(ns: String, variant: String, type: TypeReference<T>, loader: () -> T): T {
        lookups += ns to variant
        return loader()
    }

    override fun invalidate(ns: String) {
        invalidated += ns
    }
}
