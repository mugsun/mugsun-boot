package com.mugsun.boot.ai.service;

import cn.dev33.satoken.stp.StpUtil;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiMessage;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.entity.AiSession;
import com.mugsun.boot.ai.mapper.AiBillMapper;
import com.mugsun.boot.ai.mapper.AiMessageMapper;
import com.mugsun.boot.ai.mapper.AiSessionMapper;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import reactor.core.publisher.Flux;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * regenerate 回归：不重复写提问、仅替换最后一条助手消息、限本人会话、SSE 与 stream 同形。
 */
class AiChatRegenerateTest {

	private static final long UID = 42L;
	private static final long SID = 100L;
	private static final long USER_MSG = 10L;
	private static final long ASST_MSG = 11L;
	private static final long OLD_ASST = 9L;
	private static final long MODEL_ID = 7L;

	private AiModuleService moduleService;
	private AiSessionMapper sessionMapper;
	private AiMessageMapper messageMapper;
	private AiBillMapper billMapper;
	private AiModelBizService modelBizService;
	private AiKnowledgeBizService knowledgeBizService;
	private AiLlmClient llmClient;
	private AiChatBizService service;
	private AiStreamCancellation cancellations;
	private AiQuotaBizService quotas;
	private MockedStatic<StpUtil> stp;

	@BeforeEach
	void setUp() {
		moduleService = mock(AiModuleService.class);
		sessionMapper = mock(AiSessionMapper.class);
		messageMapper = mock(AiMessageMapper.class);
		billMapper = mock(AiBillMapper.class);
		modelBizService = mock(AiModelBizService.class);
		knowledgeBizService = mock(AiKnowledgeBizService.class);
		llmClient = mock(AiLlmClient.class);
		cancellations = new AiStreamCancellation(com.mugsun.boot.cache.ReplicaInvalidations.local(), java.util.Optional.empty(), true);
		quotas = mock(AiQuotaBizService.class);
		when(quotas.confirm(any(), any(), anyLong(), any())).thenReturn(true);
		when(messageMapper.insert(any(AiMessage.class))).thenReturn(1);
		when(messageMapper.claimGeneration(any())).thenReturn(1);
		when(messageMapper.finishGeneration(any())).thenReturn(1);
		when(billMapper.insert(any(com.mugsun.boot.ai.entity.AiBill.class))).thenReturn(1);
		when(sessionMapper.addTotals(any(), any(), anyInt(), anyInt())).thenReturn(1);
		service = new AiChatBizService(moduleService, sessionMapper, messageMapper, billMapper,
			modelBizService, knowledgeBizService, llmClient, new ObjectMapper(), quotas,
			new AiSettlementService(quotas, billMapper, messageMapper, sessionMapper), cancellations,
			new AiGenerationService(messageMapper));
		stp = mockStatic(StpUtil.class);
		stp.when(StpUtil::isLogin).thenReturn(true);
		stp.when(StpUtil::getLoginIdAsLong).thenReturn(UID);
	}

	@AfterEach
	void tearDown() {
		stp.close();
	}

	@Test
	void rejectsWhenNotLastAssistant() {
		stubOwnSession();
		AiMessage target = assistant(OLD_ASST, AiConstants.MSG_STATUS_DONE, "旧回复");
		when(messageMapper.selectOneById(OLD_ASST)).thenReturn(target);
		when(messageMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(assistant(ASST_MSG, AiConstants.MSG_STATUS_DONE, "最新"));

		assertThatThrownBy(() -> service.regenerate(SID, OLD_ASST, null, null, null))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("最后一条");
		verify(messageMapper, never()).insert(any());
		verify(messageMapper, never()).update(any());
	}

	@Test
	void rejectsForeignSession() {
		AiSession foreign = session(999L);
		when(sessionMapper.selectOneById(SID)).thenReturn(foreign);

		assertThatThrownBy(() -> service.regenerate(SID, ASST_MSG, null, null, null))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("不存在");
		verify(messageMapper, never()).selectOneById(anyLong());
	}

	@Test
	void rejectsMessageFromOtherSession() {
		stubOwnSession();
		AiMessage other = assistant(ASST_MSG, AiConstants.MSG_STATUS_DONE, "x");
		other.setSessionId(SID + 1);
		when(messageMapper.selectOneById(ASST_MSG)).thenReturn(other);

		assertThatThrownBy(() -> service.regenerate(SID, ASST_MSG, null, null, null))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("不存在");
	}

	@Test
	void rejectsUserRoleMessage() {
		stubOwnSession();
		AiMessage user = new AiMessage();
		user.setId(ASST_MSG);
		user.setSessionId(SID);
		user.setRole(AiConstants.ROLE_USER);
		user.setContent("提问");
		when(messageMapper.selectOneById(ASST_MSG)).thenReturn(user);

		assertThatThrownBy(() -> service.regenerate(SID, ASST_MSG, null, null, null))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("不存在");
	}

	@Test
	void doesNotInsertUserAndOverwritesAssistantInPlace() throws Exception {
		stubOwnSession();
		stubActiveChatModel();
		AiMessage asst = assistant(ASST_MSG, AiConstants.MSG_STATUS_FAILED, "失败内容");
		AiMessage user = userMessage(USER_MSG, "原提问");
		when(messageMapper.selectOneById(ASST_MSG)).thenReturn(asst);
		// last assistant, then preceding user, then buildHistory list
		when(messageMapper.selectOneByQuery(any(QueryWrapper.class)))
			.thenReturn(asst, user);
		when(messageMapper.selectListByQuery(any(QueryWrapper.class)))
			.thenReturn(List.of(user, resetStreaming(asst)));

		CountDownLatch done = new CountDownLatch(1);
		AtomicReference<List<Map<String, String>>> historyRef = new AtomicReference<>();
		doAnswer(inv -> {
			@SuppressWarnings("unchecked")
			List<Map<String, String>> history = inv.getArgument(1);
			historyRef.set(history);
			when(llmClient.extractDeltaContent(any())).thenReturn("新");
			when(llmClient.extractUsage(any())).thenReturn(new int[]{1, 2, 3});
			done.countDown();
			return Flux.just("v1");
		}).when(llmClient).reservedStream(any(), any(), anyInt());

		SseEmitter emitter = service.regenerate(SID, ASST_MSG, null, "req-regen-01", null);
		assertThat(emitter).isNotNull();
		assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

		verify(messageMapper, never()).insert(any());
		ArgumentCaptor<AiMessage> updated = ArgumentCaptor.forClass(AiMessage.class);
		verify(messageMapper).claimGeneration(any());
		verify(messageMapper, timeout(5000)).finishGeneration(updated.capture());
		AiMessage lastUpdate = updated.getValue();
		assertThat(lastUpdate.getId()).isEqualTo(ASST_MSG);
		assertThat(lastUpdate.getRequestId()).isEqualTo("req-regen-01");
		assertThat(lastUpdate.getStatus()).isEqualTo(AiConstants.MSG_STATUS_DONE);
		assertThat(lastUpdate.getContent()).isEqualTo("新");
		assertThat(lastUpdate.getGenerationVersion()).isEqualTo(2L);

		assertThat(historyRef.get()).isNotNull();
		assertThat(historyRef.get().stream().filter(m -> "user".equals(m.get("role"))).count()).isGreaterThanOrEqualTo(1);
	}

	@Test
	void sseDoneCarriesSameShapeAsStream() throws Exception {
		stubOwnSession();
		stubActiveChatModel();
		AiMessage asst = assistant(ASST_MSG, AiConstants.MSG_STATUS_DONE, "旧");
		AiMessage user = userMessage(USER_MSG, "问");
		when(messageMapper.selectOneById(ASST_MSG)).thenReturn(asst);
		when(messageMapper.selectOneByQuery(any(QueryWrapper.class))).thenReturn(asst, user);
		when(messageMapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(user));

		when(llmClient.extractDeltaContent(any())).thenReturn("v1");
		when(llmClient.extractUsage(any())).thenReturn(new int[]{0, 1, 1});
		when(llmClient.reservedStream(any(), any(), anyInt())).thenReturn(Flux.just("v1"));

		SseEmitter emitter = service.regenerate(SID, ASST_MSG, MODEL_ID, "reqabcd12", null);
		assertThat(emitter).isNotNull();
		verify(billMapper, timeout(5000)).insert(any());
		verify(llmClient).reservedStream(any(), any(), eq(2048));
	}

	@Test
	void historyFailureReleasesRequestIdBeforeReturning() {
		stubOwnSession();
		stubActiveChatModel();
		when(messageMapper.selectListByQuery(any(QueryWrapper.class))).thenThrow(new IllegalStateException("history"));
		assertThatThrownBy(() -> service.stream(SID, MODEL_ID, "v1", "req-test-01"))
			.isInstanceOf(IllegalStateException.class).hasMessage("history");
		assertThat(cancellations.running("000000", "req-test-01")).isFalse();
		verify(llmClient, never()).reservedStream(any(), any(), anyInt());
	}

	@ParameterizedTest
	@ValueSource(strings = {"completion", "timeout", "error"})
	@SuppressWarnings("unchecked")
	void duplicateCannotOverwriteOwnerAndEmitterClosureCancelsWorker(String cause) throws Exception {
		stubOwnSession();
		stubActiveChatModel();
		String rid = "req-test-02";
		var started = new CountDownLatch(1);
		var interrupted = new CountDownLatch(1);
		when(llmClient.reservedStream(any(), any(), anyInt())).thenReturn(Flux.<String>never()
			.doOnSubscribe(s -> started.countDown()).doOnCancel(interrupted::countDown));
		try (var ignored = mockConstruction(SseEmitter.class)) {
			SseEmitter emitter = service.stream(SID, MODEL_ID, "v1", rid);
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(cancellations.running("000000", rid)).isTrue();
			assertThatThrownBy(() -> service.stream(SID, MODEL_ID, "v2", rid))
				.isInstanceOf(ServiceException.class).hasMessageContaining("请勿重复发送");
			assertThat(cancellations.running("000000", rid)).isTrue();
			verify(messageMapper, times(2)).insert(any(AiMessage.class));
			if ("error".equals(cause)) {
				ArgumentCaptor<Consumer<Throwable>> callback = ArgumentCaptor.forClass(Consumer.class);
				verify(emitter).onError(callback.capture());
				callback.getValue().accept(new IllegalStateException("closed"));
			} else {
				var callback = ArgumentCaptor.forClass(Runnable.class);
				if ("completion".equals(cause)) {
					verify(emitter).onCompletion(callback.capture());
				} else {
					verify(emitter).onTimeout(callback.capture());
				}
				callback.getValue().run();
			}
			assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
			verify(quotas, timeout(5000)).release("000000", rid);
			verify(messageMapper, timeout(5000)).finishGeneration(org.mockito.ArgumentMatchers.argThat(
				msg -> AiConstants.MSG_STATUS_CANCELED.equals(msg.getStatus())));
		}
	}

	private void stubOwnSession() {
		when(sessionMapper.selectOneById(SID)).thenReturn(session(UID));
	}

	private void stubActiveChatModel() {
		AiModel model = new AiModel();
		model.setId(MODEL_ID);
		model.setModelName("demo");
		model.setModelType(AiConstants.MODEL_TYPE_CHAT);
		model.setActivateFlag(AiConstants.FLAG_YES);
		when(modelBizService.requireRaw(MODEL_ID)).thenReturn(model);
		when(modelBizService.requireDefaultChat()).thenReturn(model);
	}

	private static AiSession session(long userId) {
		AiSession s = new AiSession();
		s.setId(SID);
		s.setUserId(userId);
		s.setTenantId("000000");
		s.setModelId(MODEL_ID);
		s.setMessageCount(4);
		s.setTotalTokens(10);
		s.setSource(AiConstants.SOURCE_ASSISTANT);
		return s;
	}

	private static AiMessage assistant(long id, String status, String content) {
		AiMessage m = new AiMessage();
		m.setGenerationVersion(1L);
		m.setId(id);
		m.setSessionId(SID);
		m.setUserId(UID);
		m.setRole(AiConstants.ROLE_ASSISTANT);
		m.setStatus(status);
		m.setContent(content);
		m.setModelId(MODEL_ID);
		m.setRequestId("old-req-01");
		m.setTenantId("000000");
		return m;
	}

	private static AiMessage userMessage(long id, String content) {
		AiMessage m = new AiMessage();
		m.setGenerationVersion(1L);
		m.setId(id);
		m.setSessionId(SID);
		m.setUserId(UID);
		m.setRole(AiConstants.ROLE_USER);
		m.setStatus(AiConstants.MSG_STATUS_DONE);
		m.setContent(content);
		m.setTenantId("000000");
		return m;
	}

	private static AiMessage resetStreaming(AiMessage src) {
		AiMessage m = assistant(src.getId(), AiConstants.MSG_STATUS_STREAMING, "");
		m.setRequestId("req-regen-01");
		return m;
	}
}
