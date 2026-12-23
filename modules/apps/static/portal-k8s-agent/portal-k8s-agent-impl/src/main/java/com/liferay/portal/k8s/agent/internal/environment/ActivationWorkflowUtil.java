/**
 * SPDX-FileCopyrightText: (c) 2026 Liferay, Inc. https://liferay.com
 * SPDX-License-Identifier: LGPL-2.1-or-later OR LicenseRef-Liferay-DXP-EULA-2.0.0-2023-06
 */

package com.liferay.portal.k8s.agent.internal.environment;

import com.liferay.portal.k8s.agent.internal.constants.ResourceDefinitionContextConstants;
import com.liferay.portal.kernel.lock.Lock;
import com.liferay.portal.kernel.lock.LockManager;
import com.liferay.portal.kernel.log.Log;
import com.liferay.portal.kernel.log.LogFactoryUtil;
import com.liferay.portal.kernel.util.HashMapBuilder;
import com.liferay.portal.kernel.util.Time;
import com.liferay.portal.kernel.util.Validator;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * @author Brian Greenwald
 */
public class ActivationWorkflowUtil {

	public static String createWorkflow(
		KubernetesClient kubernetesClient, String namespace,
		List<Map<String, Object>> parameters, String workflowTemplateName) {

		GenericKubernetesResource genericKubernetesResource =
			new GenericKubernetesResource();

		genericKubernetesResource.setAdditionalProperty(
			"spec",
			HashMapBuilder.<String, Object>put(
				"arguments", Collections.singletonMap("parameters", parameters)
			).put(
				"workflowTemplateRef",
				Collections.singletonMap("name", workflowTemplateName)
			).build());
		genericKubernetesResource.setApiVersion("argoproj.io/v1alpha1");
		genericKubernetesResource.setKind("Workflow");

		ObjectMeta objectMeta = new ObjectMeta();

		objectMeta.setGenerateName(workflowTemplateName + "-");
		objectMeta.setNamespace(namespace);

		genericKubernetesResource.setMetadata(objectMeta);

		genericKubernetesResource = kubernetesClient.genericKubernetesResources(
			ResourceDefinitionContextConstants.WORKFLOW
		).inNamespace(
			namespace
		).create(
			genericKubernetesResource
		);

		objectMeta = genericKubernetesResource.getMetadata();

		return objectMeta.getName();
	}

	public static GenericKubernetesResource
		getLiferayEnvironmentGenericKubernetesResource(
			KubernetesClient kubernetesClient, String namespace) {

		GenericKubernetesResourceList genericKubernetesResourceList =
			kubernetesClient.genericKubernetesResources(
				ResourceDefinitionContextConstants.LIFERAY_ENVIRONMENT
			).inNamespace(
				namespace
			).list();

		List<GenericKubernetesResource> genericKubernetesResources =
			genericKubernetesResourceList.getItems();

		if (genericKubernetesResources.isEmpty()) {
			return null;
		}

		return genericKubernetesResources.get(0);
	}

	public static Map<?, ?> getMap(String key, Map<?, ?> map) {
		Object value = map.get(key);

		if (value instanceof Map) {
			return (Map<?, ?>)value;
		}

		return Collections.emptyMap();
	}

	public static Map<String, Object> getParameter(String name, String value) {
		return HashMapBuilder.<String, Object>put(
			"name", name
		).put(
			"value", value
		).build();
	}

	public static String getUnfinishedWorkflowName(
		KubernetesClient kubernetesClient, String namespace,
		Predicate<String> predicate, String workflowTemplateName) {

		GenericKubernetesResourceList genericKubernetesResourceList =
			kubernetesClient.genericKubernetesResources(
				ResourceDefinitionContextConstants.WORKFLOW
			).inNamespace(
				namespace
			).withoutLabel(
				"workflows.argoproj.io/completed", "true"
			).list();

		for (GenericKubernetesResource genericKubernetesResource :
				genericKubernetesResourceList.getItems()) {

			Map<?, ?> workflowTemplateRef = getMap(
				"workflowTemplateRef",
				getMap(
					"spec",
					genericKubernetesResource.getAdditionalProperties()));

			if (!Objects.equals(
					workflowTemplateRef.get("name"), workflowTemplateName)) {

				continue;
			}

			ObjectMeta objectMeta = genericKubernetesResource.getMetadata();

			if (predicate.test(objectMeta.getName())) {
				return objectMeta.getName();
			}
		}

		return null;
	}

	public static Map<?, ?> getWorkflowStatus(
		KubernetesClientProvider kubernetesClientProvider,
		String workflowName) {

		if (Validator.isNull(workflowName)) {
			return Collections.emptyMap();
		}

		try {
			KubernetesClient kubernetesClient =
				kubernetesClientProvider.getKubernetesClient();

			if (kubernetesClient == null) {
				return Collections.emptyMap();
			}

			GenericKubernetesResource genericKubernetesResource =
				kubernetesClient.genericKubernetesResources(
					ResourceDefinitionContextConstants.WORKFLOW
				).inNamespace(
					kubernetesClientProvider.getNamespace()
				).withName(
					workflowName
				).get();

			if (genericKubernetesResource == null) {
				return null;
			}

			return getMap(
				"status", genericKubernetesResource.getAdditionalProperties());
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

	public static String getWorkflowTemplateName(
		String annotationName, String defaultWorkflowTemplateName,
		ObjectMeta objectMeta) {

		Map<String, String> annotations = objectMeta.getAnnotations();

		if (annotations != null) {
			String workflowTemplateName = annotations.get(annotationName);

			if (Validator.isNotNull(workflowTemplateName)) {
				return workflowTemplateName;
			}
		}

		return defaultWorkflowTemplateName;
	}

	public static boolean hasWorkflowTemplate(
		KubernetesClient kubernetesClient, String namespace,
		String workflowTemplateName) {

		GenericKubernetesResource genericKubernetesResource =
			kubernetesClient.genericKubernetesResources(
				ResourceDefinitionContextConstants.WORKFLOW_TEMPLATE
			).inNamespace(
				namespace
			).withName(
				workflowTemplateName
			).get();

		if (genericKubernetesResource != null) {
			return true;
		}

		return false;
	}

	public static void lock(
			String className, LockManager lockManager, String namespace,
			String owner)
		throws InterruptedException {

		String expectedOwner = null;

		while (true) {
			Lock lock = lockManager.lock(
				className, namespace, expectedOwner, owner);

			if (owner.equals(lock.getOwner())) {
				return;
			}

			Date createDate = lock.getCreateDate();

			if ((System.currentTimeMillis() - createDate.getTime()) >
					Time.MINUTE) {

				expectedOwner = lock.getOwner();

				continue;
			}

			expectedOwner = null;

			Thread.sleep(Time.SECOND / 4);
		}
	}

	private static final Log _log = LogFactoryUtil.getLog(
		ActivationWorkflowUtil.class);

}