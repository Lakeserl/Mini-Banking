package com.lakeserl.mini_banking.withdrawal.domain.events;

import java.util.UUID;

import com.lakeserl.mini_banking.shared.domain.DomainEvent;

public record WithdrawalDebited(UUID withdrawalId) implements DomainEvent {
}
