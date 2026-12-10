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
import com.liferay.portal.k8s.agent.internal.constants.ResourceDefinitionContextConstants;
import com.liferay.portal.kernel.log.Log;
import com.liferay.portal.kernel.log.LogFactoryUtil;
import com.liferay.portal.kernel.util.GetterUtil;
import com.liferay.portal.kernel.util.HashMapBuilder;
import com.liferay.portal.kernel.util.StringUtil;
import com.liferay.portal.kernel.util.Validator;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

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
					liferayEnvironment.getLastActivationRequest(),
					workflowName) &&
				Objects.equals(
					liferayEnvironmentCondition.getReason(),
					"ActivationRejected")) {

				return _toOnlineActivationOutcome(
					liferayEnvironmentCondition,
					OnlineActivationOutcomeStatus.REJECTED);
			}
		}

		Map<?, ?> status = _getWorkflowStatus(workflowName);

		Object phase = status.get("phase");

		if (Objects.equals(phase, "Error") || Objects.equals(phase, "Failed")) {
			return new OnlineActivationOutcome(
				GetterUtil.getString(status.get("message")),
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

		_lock.lock();

		try {
			return _submit(activationCode.trim());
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
			_lock.unlock();
		}

		return new OnlineActivationSubmission(
			OnlineActivationSubmissionStatus.API_UNAVAILABLE, null);
	}

	@Deactivate
	protected void deactivate() {
		_kubernetesClientProvider.close();
	}

	private Map<?, ?> _getMap(Map<?, ?> map, String key) {
		Object value = map.get(key);

		if (value instanceof Map) {
			return (Map<?, ?>)value;
		}

		return Collections.emptyMap();
	}

	private Map<String, Object> _getParameter(String name, String value) {
		return HashMapBuilder.<String, Object>put(
			"name", name
		).put(
			"value", value
		).build();
	}

	private Map<String, Object> _getSpec(
		String activationCode, String liferayEnvironmentName,
		String workflowTemplateName) {

		return HashMapBuilder.<String, Object>put(
			"arguments",
			Collections.singletonMap(
				"parameters",
				Arrays.asList(
					_getParameter("activation-code", activationCode),
					_getParameter(
						"liferay-environment-name", liferayEnvironmentName)))
		).put(
			"workflowTemplateRef",
			Collections.singletonMap("name", workflowTemplateName)
		).build();
	}

	private Map<?, ?> _getWorkflowStatus(String workflowName) {
		if (Validator.isNull(workflowName)) {
			return Collections.emptyMap();
		}

		try {
			KubernetesClient kubernetesClient =
				_kubernetesClientProvider.getKubernetesClient();

			if (kubernetesClient == null) {
				return Collections.emptyMap();
			}

			GenericKubernetesResource genericKubernetesResource =
				kubernetesClient.genericKubernetesResources(
					ResourceDefinitionContextConstants.WORKFLOW
				).inNamespace(
					_kubernetesClientProvider.getNamespace()
				).withName(
					workflowName
				).get();

			if (genericKubernetesResource == null) {
				return Collections.emptyMap();
			}

			return _getMap(
				genericKubernetesResource.getAdditionalProperties(), "status");
		}
		catch (Exception exception) {
			if (_log.isDebugEnabled()) {
				_log.debug(
					"Unable to get workflow \"" + workflowName + "\"",
					exception);
			}

			return Collections.emptyMap();
		}
	}

	private String _getWorkflowTemplateName(ObjectMeta objectMeta) {
		Map<String, String> annotations = objectMeta.getAnnotations();

		if (annotations != null) {
			String workflowTemplateName = annotations.get(
				"licensing.liferay.com/online-activation-workflow-template");

			if (Validator.isNotNull(workflowTemplateName)) {
				return workflowTemplateName;
			}
		}

		return "online-activation-workflow-template";
	}

	private OnlineActivationSubmission _submit(String activationCode) {
		KubernetesClient kubernetesClient =
			_kubernetesClientProvider.getKubernetesClient();

		if (kubernetesClient == null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null);
		}

		String namespace = _kubernetesClientProvider.getNamespace();

		GenericKubernetesResourceList liferayEnvironmentList =
			kubernetesClient.genericKubernetesResources(
				ResourceDefinitionContextConstants.LIFERAY_ENVIRONMENT
			).inNamespace(
				namespace
			).list();

		List<GenericKubernetesResource> liferayEnvironments =
			liferayEnvironmentList.getItems();

		if (liferayEnvironments.isEmpty()) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null);
		}

		GenericKubernetesResource liferayEnvironment = liferayEnvironments.get(
			0);

		Map<String, Object> additionalProperties =
			liferayEnvironment.getAdditionalProperties();

		Map<?, ?> status = _getMap(additionalProperties, "status");

		if (status.get("activatedAt") != null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.ALREADY_ACTIVATED, null);
		}

		Map<?, ?> spec = _getMap(additionalProperties, "spec");

		if (GetterUtil.getBoolean(spec.get("offline"))) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.OFFLINE_ENVIRONMENT, null);
		}

		ObjectMeta liferayEnvironmentObjectMeta =
			liferayEnvironment.getMetadata();

		String workflowTemplateName = _getWorkflowTemplateName(
			liferayEnvironmentObjectMeta);

		GenericKubernetesResource workflowTemplate =
			kubernetesClient.genericKubernetesResources(
				ResourceDefinitionContextConstants.WORKFLOW_TEMPLATE
			).inNamespace(
				namespace
			).withName(
				workflowTemplateName
			).get();

		if (workflowTemplate == null) {
			return new OnlineActivationSubmission(
				OnlineActivationSubmissionStatus.WORKFLOW_TEMPLATE_MISSING,
				null);
		}

		GenericKubernetesResourceList workflowList =
			kubernetesClient.genericKubernetesResources(
				ResourceDefinitionContextConstants.WORKFLOW
			).inNamespace(
				namespace
			).withoutLabel(
				"workflows.argoproj.io/completed", "true"
			).list();

		for (GenericKubernetesResource workflow : workflowList.getItems()) {
			Map<?, ?> workflowSpec = _getMap(
				workflow.getAdditionalProperties(), "spec");

			Map<?, ?> workflowTemplateRef = _getMap(
				workflowSpec, "workflowTemplateRef");

			if (Objects.equals(
					workflowTemplateRef.get("name"), workflowTemplateName)) {

				ObjectMeta workflowObjectMeta = workflow.getMetadata();

				return new OnlineActivationSubmission(
					OnlineActivationSubmissionStatus.IN_PROGRESS,
					workflowObjectMeta.getName());
			}
		}

		GenericKubernetesResource workflow = new GenericKubernetesResource();

		workflow.setAdditionalProperty(
			"spec",
			_getSpec(
				activationCode, liferayEnvironmentObjectMeta.getName(),
				workflowTemplateName));
		workflow.setApiVersion("argoproj.io/v1alpha1");
		workflow.setKind("Workflow");

		ObjectMeta workflowObjectMeta = new ObjectMeta();

		workflowObjectMeta.setGenerateName(workflowTemplateName + "-");
		workflowObjectMeta.setNamespace(namespace);

		workflow.setMetadata(workflowObjectMeta);

		workflow = kubernetesClient.genericKubernetesResources(
			ResourceDefinitionContextConstants.WORKFLOW
		).inNamespace(
			namespace
		).create(
			workflow
		);

		workflowObjectMeta = workflow.getMetadata();

		return new OnlineActivationSubmission(
			OnlineActivationSubmissionStatus.SUBMITTED,
			workflowObjectMeta.getName());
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

	private final Lock _lock = new ReentrantLock();

}