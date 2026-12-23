/**
 * SPDX-FileCopyrightText: (c) 2026 Liferay, Inc. https://liferay.com
 * SPDX-License-Identifier: LGPL-2.1-or-later OR LicenseRef-Liferay-DXP-EULA-2.0.0-2023-06
 */

package com.liferay.portal.k8s.agent.internal.environment;

import com.liferay.portal.k8s.agent.environment.KubernetesEnvironment;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironmentDetector;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironmentReason;
import com.liferay.portal.k8s.agent.environment.LiferayEnvironment;
import com.liferay.portal.k8s.agent.environment.LiferayEnvironmentCondition;
import com.liferay.portal.k8s.agent.environment.LiferayEnvironmentProvider;
import com.liferay.portal.k8s.agent.environment.OnlineActivationOutcome;
import com.liferay.portal.k8s.agent.environment.OnlineActivationOutcomeStatus;
import com.liferay.portal.k8s.agent.environment.OnlineActivationSubmission;
import com.liferay.portal.k8s.agent.environment.OnlineActivationSubmissionStatus;
import com.liferay.portal.k8s.agent.environment.OnlineActivationSubmitter;
import com.liferay.portal.kernel.lock.LockManager;
import com.liferay.portal.kernel.log.Log;
import com.liferay.portal.kernel.log.LogFactoryUtil;
import com.liferay.portal.kernel.util.GetterUtil;
import com.liferay.portal.kernel.util.StringUtil;
import com.liferay.portal.kernel.util.Validator;
import com.liferay.portal.kernel.uuid.PortalUUIDUtil;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;

/**
 * @author Brian Greenwald
 */
@Component(service = OnlineActivationSubmitter.class)
public class OnlineActivationSubmitterImpl
	implements OnlineActivationSubmitter {

	public OnlineActivationSubmitterImpl() {
		this(new KubernetesClientProvider());
	}

	public OnlineActivationSubmitterImpl(
		KubernetesClientProvider kubernetesClientProvider) {

		_kubernetesClientProvider = kubernetesClientProvider;
	}

	@Override
	public OnlineActivationOutcome getOnlineActivationOutcome(
		String workflowName) {

		LiferayEnvironment liferayEnvironment =
			_liferayEnvironmentProvider.getLiferayEnvironment();

		if (liferayEnvironment != null) {
			LiferayEnvironmentCondition liferayEnvironmentCondition =
				liferayEnvironment.getLiferayEnvironmentCondition("Activated");

			if (liferayEnvironment.getActivatedDate() != null) {
				return _toOnlineActivationOutcome(
					liferayEnvironmentCondition,
					OnlineActivationOutcomeStatus.ACCEPTED);
			}

			if ((liferayEnvironmentCondition != null) &&
				Objects.equals(
					liferayEnvironment.getLastActivationWorkflowName(),
					workflowName) &&
				Objects.equals(
					liferayEnvironmentCondition.getReason(),
					"ActivationRejected")) {

				return _toOnlineActivationOutcome(
					liferayEnvironmentCondition,
					OnlineActivationOutcomeStatus.REJECTED);
			}
		}

		Map<?, ?> workflowStatus = ActivationWorkflowUtil.getWorkflowStatus(
			_kubernetesClientProvider, workflowName);

		if (workflowStatus == null) {
			return new OnlineActivationOutcome(
				null, OnlineActivationOutcomeStatus.PENDING, null);
		}

		Object phase = workflowStatus.get("phase");

		if (Objects.equals(phase, "Error") || Objects.equals(phase, "Failed")) {
			return new OnlineActivationOutcome(
				GetterUtil.getString(workflowStatus.get("message")),
				OnlineActivationOutcomeStatus.FAILED,
				GetterUtil.getString(phase));
		}

		return new OnlineActivationOutcome(
			null, OnlineActivationOutcomeStatus.PENDING, null);
	}

	@Override
	public OnlineActivationSubmission submit(String activationCode) {
		if (Validator.isBlank(StringUtil.trim(activationCode))) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.INVALID_ACTIVATION_CODE, null);
		}

		KubernetesEnvironment kubernetesEnvironment =
			_kubernetesEnvironmentDetector.getKubernetesEnvironment();

		if (kubernetesEnvironment.getKubernetesEnvironmentReason() !=
				KubernetesEnvironmentReason.OPERATOR_VALID) {

			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null);
		}

		String namespace = _kubernetesClientProvider.getNamespace();

		if (namespace == null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null);
		}

		String owner = PortalUUIDUtil.generate();

		try {
			ActivationWorkflowUtil.lock(
				OnlineActivationSubmitter.class.getName(), _lockManager,
				namespace, owner);

			return _submit(activationCode.trim(), namespace);
		}
		catch (InterruptedException interruptedException) {
			if (_log.isDebugEnabled()) {
				_log.debug(interruptedException);
			}

			Thread currentThread = Thread.currentThread();

			currentThread.interrupt();
		}
		catch (KubernetesClientException kubernetesClientException) {
			int code = kubernetesClientException.getCode();

			if ((code == 401) || (code == 403)) {
				return new OnlineActivationSubmission(
					OnlineActivationSubmissionStatus.ACCESS_DENIED, null);
			}

			if (_log.isDebugEnabled()) {
				_log.debug(
					"Unable to submit the online activation workflow with " +
						"status code " + code);
			}
		}
		catch (Exception exception) {
			if (_log.isDebugEnabled()) {
				Class<?> clazz = exception.getClass();

				_log.debug(
					"Unable to submit the online activation workflow: " +
						clazz.getName());
			}
		}
		finally {
			_lockManager.unlock(
				OnlineActivationSubmitter.class.getName(), namespace, owner);
		}

		return new OnlineActivationSubmission(
			OnlineActivationSubmissionStatus.API_UNAVAILABLE, null);
	}

	@Deactivate
	protected void deactivate() {
		_kubernetesClientProvider.close();
	}

	private boolean _isRejected(Map<?, ?> status, String workflowName) {
		if (!Objects.equals(
				status.get("lastActivationWorkflowName"), workflowName)) {

			return false;
		}

		Object conditions = status.get("conditions");

		if (!(conditions instanceof List)) {
			return false;
		}

		for (Object condition : (List<?>)conditions) {
			if (!(condition instanceof Map)) {
				continue;
			}

			Map<?, ?> conditionMap = (Map<?, ?>)condition;

			if (Objects.equals(conditionMap.get("type"), "Activated")) {
				return Objects.equals(
					conditionMap.get("reason"), "ActivationRejected");
			}
		}

		return false;
	}

	private OnlineActivationSubmission _submit(
		String activationCode, String namespace) {

		KubernetesClient kubernetesClient =
			_kubernetesClientProvider.getKubernetesClient();

		if (kubernetesClient == null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null);
		}

		GenericKubernetesResource genericKubernetesResource =
			ActivationWorkflowUtil.
				getLiferayEnvironmentGenericKubernetesResource(
					kubernetesClient, namespace);

		if (genericKubernetesResource == null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null);
		}

		Map<String, Object> additionalProperties =
			genericKubernetesResource.getAdditionalProperties();

		Map<?, ?> status = ActivationWorkflowUtil.getMap(
			"status", additionalProperties);

		if (status.get("activatedAt") != null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.ALREADY_ACTIVATED, null);
		}

		Map<?, ?> spec = ActivationWorkflowUtil.getMap(
			"spec", additionalProperties);

		if (GetterUtil.getBoolean(spec.get("offline"))) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OFFLINE_ENVIRONMENT, null);
		}

		ObjectMeta objectMeta = genericKubernetesResource.getMetadata();

		String workflowTemplateName =
			ActivationWorkflowUtil.getWorkflowTemplateName(
				"licensing.liferay.com/online-activation-workflow-template",
				"online-activation-workflow-template", objectMeta);

		if (!ActivationWorkflowUtil.hasWorkflowTemplate(
				kubernetesClient, namespace, workflowTemplateName)) {

			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.WORKFLOW_TEMPLATE_MISSING,
				null);
		}

		String unfinishedWorkflowName =
			ActivationWorkflowUtil.getUnfinishedWorkflowName(
				kubernetesClient, namespace,
				workflowName -> !_isRejected(status, workflowName),
				workflowTemplateName);

		if (unfinishedWorkflowName != null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.IN_PROGRESS,
				unfinishedWorkflowName);
		}

		return new OnlineActivationSubmission(
			OnlineActivationSubmissionStatus.SUBMITTED,
			ActivationWorkflowUtil.createWorkflow(
				kubernetesClient, namespace,
				Arrays.asList(
					ActivationWorkflowUtil.getParameter(
						"activation-code", activationCode),
					ActivationWorkflowUtil.getParameter(
						"liferay-environment-name", objectMeta.getName())),
				workflowTemplateName));
	}

	private OnlineActivationOutcome _toOnlineActivationOutcome(
		LiferayEnvironmentCondition liferayEnvironmentCondition,
		OnlineActivationOutcomeStatus onlineActivationOutcomeStatus) {

		if (liferayEnvironmentCondition == null) {
			return new OnlineActivationOutcome(
				null, onlineActivationOutcomeStatus, null);
		}

		return new OnlineActivationOutcome(
			liferayEnvironmentCondition.getMessage(),
			onlineActivationOutcomeStatus,
			liferayEnvironmentCondition.getReason());
	}

	private static final Log _log = LogFactoryUtil.getLog(
		OnlineActivationSubmitterImpl.class);

	private final KubernetesClientProvider _kubernetesClientProvider;

	@Reference
	private KubernetesEnvironmentDetector _kubernetesEnvironmentDetector;

	@Reference
	private LiferayEnvironmentProvider _liferayEnvironmentProvider;

	@Reference
	private LockManager _lockManager;

}