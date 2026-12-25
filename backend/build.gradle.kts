// 모듈마다 Kotlin 플러그인을 따로 읽지 않게 한 번만 올린다. 버전을 바꾸면 각 모듈의 plugins 도 함께 바꾼다
plugins {
    kotlin("jvm") version "2.2.21" apply false
}
