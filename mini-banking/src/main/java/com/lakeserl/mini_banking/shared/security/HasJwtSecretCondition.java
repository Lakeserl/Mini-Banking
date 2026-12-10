package com.lakeserl.mini_banking.shared.security;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

final class HasJwtSecretCondition implements Condition {

	static final String JWT_SECRET_PROPERTY = "security.jwt.secret";
	private static final String[] EXTERNAL_JWT_PROPERTIES = {
			"spring.security.oauth2.resourceserver.jwt.issuer-uri",
			"spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
			"spring.security.oauth2.resourceserver.jwt.public-key-location"
	};

	@Override
	public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
		var env = context.getEnvironment();
		if (!StringUtils.hasText(env.getProperty(JWT_SECRET_PROPERTY))) {
			return false;
		}
		for (String property : EXTERNAL_JWT_PROPERTIES) {
			if (StringUtils.hasText(env.getProperty(property))) {
				return false;
			}
		}
		return true;
	}
}
