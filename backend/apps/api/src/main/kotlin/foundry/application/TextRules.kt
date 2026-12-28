package foundry.application

/**
 * 사람이 쓴 문구의 글자 규칙. 공백만 있는 값, 제어 문자, 짝 없는 surrogate 를 받지 않는다.
 *
 * 공백은 유니코드 기준이다. ASCII 만 보면 전각 공백만 있는 값이 통과했다가 DB 의 `~ '\S'` 에서 거절돼 500 이 된다.
 * NUL 과 짝 없는 surrogate 도 PostgreSQL 이 저장하지 못한다.
 */
val ONE_LINE_TEXT = Regex("""(?sU)(?=.*\S)[^\p{Cc}\p{Cs}]+""")

/** [ONE_LINE_TEXT] 에 줄바꿈(`\n`)만 더 받는다. */
val MULTI_LINE_TEXT = Regex("""(?sU)(?=.*\S)[\n[^\p{Cc}\p{Cs}]]+""")

/** [MULTI_LINE_TEXT] 에 탭도 받는다. 대화에는 표나 코드를 붙여 넣는다. */
val MULTI_LINE_TEXT_WITH_TABS = Regex("""(?sU)(?=.*\S)[\n\t[^\p{Cc}\p{Cs}]]+""")
