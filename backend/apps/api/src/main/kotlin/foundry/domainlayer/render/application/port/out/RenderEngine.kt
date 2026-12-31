package foundry.domainlayer.render.application.port.out

import foundry.domainlayer.render.domain.model.RenderDiskFullException
import foundry.domainlayer.render.domain.model.RenderException
import foundry.domainlayer.render.domain.model.RenderedVideo
import java.io.IOException
import java.io.InputStream

/** 영상을 만드는 실행기. 오래 걸리므로 DB 트랜잭션 밖에서 부른다. */
interface RenderEngine {
    /**
     * 자리가 날 때까지 기다린 뒤 [work] 에 새 작업 폴더를 빌려준다. [work] 가 끝나면 폴더를 지운다.
     * @param inputBytes 넣을 파일 크기의 합. 비어 있어야 하는 디스크를 정한다
     * @throws RenderDiskFullException 공간이 모자란다
     * @throws InterruptedException 기다리거나 옮기거나 렌더하는 동안 interrupt 가 걸렸다. 남긴 프로세스와 파일은 없다
     */
    fun <T> use(inputBytes: Long, work: (RenderWorkspace) -> T): T
}

/** 렌더 한 번의 작업 폴더. [RenderEngine.use] 안에서만 쓴다. */
interface RenderWorkspace {
    /** @throws IOException [source] 를 읽지 못했다. 쓰지 못한 것은 [RenderDiskFullException] 이다 */
    fun addInput(name: String, source: InputStream)

    /** 앞 실행이 저장한 완성본. 넣으면 [render] 가 인코딩하지 않고 이 파일을 검사한다. 실패는 [addInput] 과 같다. */
    fun addExisting(source: InputStream)

    /** 한 번만 부른다. @throws RenderException 완성본을 만들지 못했다 */
    fun render(timelineJson: String, soundPlanJson: String?): RenderedVideo

    /** [render] 가 돌려준 완성본의 내용. 부르는 쪽이 닫는다. */
    fun open(): InputStream
}
