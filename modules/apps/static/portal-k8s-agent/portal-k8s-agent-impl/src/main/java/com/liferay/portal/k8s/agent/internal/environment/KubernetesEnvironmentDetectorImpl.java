/**
 * SPDX-FileCopyrightText: (c) 2026 Liferay, Inc. https://liferay.com
 * SPDX-License-Identifier: LGPL-2.1-or-later OR LicenseRef-Liferay-DXP-EULA-2.0.0-2023-06
 */

package com.liferay.portal.k8s.agent.internal.environment;

import com.liferay.petra.string.StringBundler;
import com.liferay.petra.string.StringPool;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironment;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironmentDetector;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironmentReason;
import com.liferay.portal.kernel.log.Log;
import com.liferay.portal.kernel.log.LogFactoryUtil;
import com.liferay.portal.kernel.util.GetterUtil;
import com.liferay.portal.kernel.util.Http;
import com.liferay.portal.kernel.util.Validator;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.DefaultKubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;

import java.io.IOException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import java.util.List;
import java.util.Map;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;

/**
 * @author Brian Greenwald
 */
@Component(service = KubernetesEnvironmentDetector.class)
public class KubernetesEnvironmentDetectorImpl
	implements KubernetesEnvironmentDetector {

	@Activate
	public KubernetesEnvironmentDetectorImpl() {
		this(
			Clock.systemUTC(), System.getenv(),
			Paths.get("/var/run/secrets/kubernetes.io/serviceaccount"));
	}

	public KubernetesEnvironmentDetectorImpl(
		Clock clock, Map<String, String> environmentVariables,
		Path serviceAccountPath) {

		_clock = clock;

		String kubernetesServiceHost = environmentVariables.get(
			"KUBERNETES_SERVICE_HOST");

		if (Validator.isNull(kubernetesServiceHost)) {
			_config = null;
			_kubernetesEnvironment = new KubernetesEnvironment(
				null,
				KubernetesEnvironmentReason.KUBERNETES_SERVICE_HOST_MISSING);
			_namespace = null;
			_tokenPath = null;

			return;
		}

		Path caCertPath = serviceAccountPath.resolve("ca.crt");
		Path namespacePath = serviceAccountPath.resolve("namespace");
		Path tokenPath = serviceAccountPath.resolve("token");

		String namespace = null;

		if (Files.isReadable(caCertPath) && Files.isReadable(tokenPath)) {
			namespace = _read(namespacePath);
		}

		if (Validator.isNull(namespace)) {
			_config = null;
			_kubernetesEnvironment = new KubernetesEnvironment(
				null, KubernetesEnvironmentReason.SERVICE_ACCOUNT_MISSING);
			_namespace = null;
			_tokenPath = null;

			return;
		}

		_namespace = namespace;
		_tokenPath = tokenPath;

		_config = Config.empty();

		_config.setCaCertFile(String.valueOf(caCertPath));
		_config.setConnectionTimeout(_TIMEOUT_MILLIS);
		_config.setMasterUrl(
			StringBundler.concat(
				Http.HTTPS_WITH_SLASH, kubernetesServiceHost, StringPool.COLON,
				GetterUtil.getString(
					environmentVariables.get("KUBERNETES_SERVICE_PORT"), "443"),
				StringPool.SLASH));
		_config.setNamespace(_namespace);
		_config.setRequestRetryBackoffLimit(0);
		_config.setRequestTimeout(_TIMEOUT_MILLIS);
	}

	@Override
	public synchronized KubernetesEnvironment getKubernetesEnvironment() {
		if (_config == null) {
			return _kubernetesEnvironment;
		}

		Instant instant = _clock.instant();

		if ((_kubernetesEnvironment != null) &&
			instant.isBefore(_expirationInstant)) {

			return _kubernetesEnvironment;
		}

		KubernetesEnvironment kubernetesEnvironment = _detect(instant);

		if (kubernetesEnvironment != null) {
			_definitiveKubernetesEnvironment = kubernetesEnvironment;
		}
		else if (_definitiveKubernetesEnvironment != null) {
			kubernetesEnvironment = _definitiveKubernetesEnvironment;
		}
		else {
			kubernetesEnvironment = new KubernetesEnvironment(
				null, KubernetesEnvironmentReason.API_UNAVAILABLE);
		}

		if (_log.isInfoEnabled() &&
			((_kubernetesEnvironment == null) ||
			 (_kubernetesEnvironment.getKubernetesEnvironmentReason() !=
				 kubernetesEnvironment.getKubernetesEnvironmentReason()))) {

			_log.info(
				"Kubernetes environment reason is " +
					kubernetesEnvironment.getKubernetesEnvironmentReason());
		}

		_expirationInstant = instant.plus(_TIME_TO_LIVE);

		_kubernetesEnvironment = kubernetesEnvironment;

		return _kubernetesEnvironment;
	}

	@Deactivate
	protected synchronized void deactivate() {
		if (_kubernetesClient != null) {
			_kubernetesClient.close();
		}
	}

	private KubernetesEnvironment _detect(Instant instant) {
		String token = _read(_tokenPath);

		if (Validator.isNull(token)) {
			return null;
		}

		_config.setOauthToken(token);

		GenericKubernetesResourceList genericKubernetesResourceList = null;

		try {
			if (_kubernetesClient == null) {
				_kubernetesClient = new DefaultKubernetesClient(_config);
			}

			genericKubernetesResourceList =
				_kubernetesClient.genericKubernetesResources(
					_resourceDefinitionContext
				).inNamespace(
					_namespace
				).list();
		}
		catch (KubernetesClientException kubernetesClientException) {
			int code = kubernetesClientException.getCode();

			if (code == 403) {
				return new KubernetesEnvironment(
					null, KubernetesEnvironmentReason.ACCESS_DENIED);
			}

			if (code == 404) {
				return new KubernetesEnvironment(
					null,
					KubernetesEnvironmentReason.
						CUSTOM_RESOURCE_DEFINITION_MISSING);
			}

			if (_log.isDebugEnabled()) {
				_log.debug(
					"Unable to list LiferayEnvironments",
					kubernetesClientException);
			}

			return null;
		}
		catch (Exception exception) {
			if (_log.isDebugEnabled()) {
				_log.debug("Unable to list LiferayEnvironments", exception);
			}

			return null;
		}

		List<GenericKubernetesResource> genericKubernetesResources =
			genericKubernetesResourceList.getItems();

		if (genericKubernetesResources.isEmpty()) {
			return new KubernetesEnvironment(
				null, KubernetesEnvironmentReason.LIFERAY_ENVIRONMENT_MISSING);
		}

		GenericKubernetesResource genericKubernetesResource =
			genericKubernetesResources.get(0);

		Map<String, Object> additionalProperties =
			genericKubernetesResource.getAdditionalProperties();

		Object status = additionalProperties.get("status");

		if (!(status instanceof Map)) {
			return new KubernetesEnvironment(
				null, KubernetesEnvironmentReason.HANDSHAKE_PENDING);
		}

		Map<?, ?> statusMap = (Map<?, ?>)status;

		String environmentId = GetterUtil.getString(
			statusMap.get("environmentId"));

		if (Validator.isNull(environmentId)) {
			return new KubernetesEnvironment(
				null, KubernetesEnvironmentReason.HANDSHAKE_PENDING);
		}

		if (GetterUtil.getInteger(statusMap.get("contractVersion")) <
				_MINIMUM_CONTRACT_VERSION) {

			return new KubernetesEnvironment(
				environmentId, KubernetesEnvironmentReason.OPERATOR_OUTDATED);
		}

		if (_isStale(
				instant,
				GetterUtil.getString(statusMap.get("lastHeartbeatTime")))) {

			return new KubernetesEnvironment(
				environmentId,
				KubernetesEnvironmentReason.OPERATOR_UNRESPONSIVE);
		}

		return new KubernetesEnvironment(
			environmentId, KubernetesEnvironmentReason.OPERATOR_VALID);
	}

	private boolean _isStale(Instant instant, String lastHeartbeatTime) {
		if (Validator.isNull(lastHeartbeatTime)) {
			return true;
		}

		try {
			Instant lastHeartbeatInstant = Instant.parse(lastHeartbeatTime);

			return lastHeartbeatInstant.isBefore(
				instant.minus(_HEARTBEAT_TIME_TO_LIVE));
		}
		catch (Exception exception) {
			if (_log.isDebugEnabled()) {
				_log.debug(exception);
			}

			return true;
		}
	}

	private String _read(Path path) {
		try {
			String content = new String(
				Files.readAllBytes(path), StandardCharsets.UTF_8);

			return content.trim();
		}
		catch (IOException ioException) {
			if (_log.isDebugEnabled()) {
				_log.debug(ioException);
			}

			return null;
		}
	}

	private static final Duration _HEARTBEAT_TIME_TO_LIVE = Duration.ofMinutes(
		30);

	private static final int _MINIMUM_CONTRACT_VERSION = 1;

	private static final Duration _TIME_TO_LIVE = Duration.ofMinutes(1);

	private static final int _TIMEOUT_MILLIS = 5000;

	private static final Log _log = LogFactoryUtil.getLog(
		KubernetesEnvironmentDetectorImpl.class);

	private static final ResourceDefinitionContext _resourceDefinitionContext =
		new ResourceDefinitionContext.Builder(
		).withGroup(
			"licensing.liferay.com"
		).withKind(
			"LiferayEnvironment"
		).withNamespaced(
			true
		).withPlural(
			"liferayenvironments"
		).withVersion(
			"v1alpha1"
		).build();

	private final Clock _clock;
	private final Config _config;
	private KubernetesEnvironment _definitiveKubernetesEnvironment;
	private Instant _expirationInstant;
	private KubernetesClient _kubernetesClient;
	private KubernetesEnvironment _kubernetesEnvironment;
	private final String _namespace;
	private final Path _tokenPath;

}