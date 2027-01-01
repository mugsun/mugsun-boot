package com.mugsun.boot.common.tx;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AfterCommitTest {

	@AfterEach
	void clear() {
		if (TransactionSynchronizationManager.isSynchronizationActive()) {
			TransactionSynchronizationManager.clearSynchronization();
		}
	}

	private static void fireAfterCommit() {
		List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
		syncs.forEach(TransactionSynchronization::afterCommit);
	}

	@Test
	void runsImmediatelyWithoutTransaction() {
		List<String> log = new ArrayList<>();
		AfterCommit.execute(() -> log.add("run"));
		assertThat(log).containsExactly("run");
	}

	@Test
	void deferredUntilCommit() {
		TransactionSynchronizationManager.initSynchronization();
		List<String> log = new ArrayList<>();
		AfterCommit.execute(() -> log.add("run"));
		assertThat(log).isEmpty();
		fireAfterCommit();
		assertThat(log).containsExactly("run");
	}

	@Test
	void nestedCallInsideAfterCommitRunsImmediately() {
		TransactionSynchronizationManager.initSynchronization();
		List<String> log = new ArrayList<>();
		AfterCommit.execute(() -> {
			log.add("outer");
			assertThat(AfterCommit.isCurrentSynchronizationCommitting()).isTrue();
			AfterCommit.execute(() -> log.add("inner"));
		});
		fireAfterCommit();
		assertThat(log).containsExactly("outer", "inner");
		assertThat(AfterCommit.isCurrentSynchronizationCommitting()).isFalse();
	}

	@Test
	void nestedRequiresNewSynchronizationInsideAfterCommitDefersUntilInnerCommit() {
		TransactionSynchronizationManager.initSynchronization();
		List<String> log = new ArrayList<>();
		AfterCommit.execute(() -> {
			log.add("outer");
			// 模拟 REQUIRES_NEW：Spring 挂起旧同步列表并创建新事务的同步列表
			List<TransactionSynchronization> suspended = TransactionSynchronizationManager.getSynchronizations();
			TransactionSynchronizationManager.clearSynchronization();
			TransactionSynchronizationManager.initSynchronization();
			try {
				assertThat(AfterCommit.isCurrentSynchronizationCommitting()).isFalse();
				AfterCommit.execute(() -> log.add("inner-after-commit"));
				assertThat(log).containsExactly("outer");
				fireAfterCommit();
				assertThat(log).containsExactly("outer", "inner-after-commit");
			} finally {
				TransactionSynchronizationManager.clearSynchronization();
				TransactionSynchronizationManager.initSynchronization();
				suspended.forEach(TransactionSynchronizationManager::registerSynchronization);
			}
			// 恢复旧事务同步后，外层仍识别为提交中，直接嵌套回调应立即执行
			assertThat(AfterCommit.isCurrentSynchronizationCommitting()).isTrue();
			AfterCommit.execute(() -> log.add("outer-tail"));
		});
		fireAfterCommit();
		assertThat(log).containsExactly("outer", "inner-after-commit", "outer-tail");
		assertThat(AfterCommit.isCurrentSynchronizationCommitting()).isFalse();
	}
}
