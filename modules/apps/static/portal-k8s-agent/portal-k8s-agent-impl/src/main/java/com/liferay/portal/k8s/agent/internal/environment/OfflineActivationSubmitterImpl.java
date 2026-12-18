/**
 * SPDX-FileCopyrightText: (c) 2026 Liferay, Inc. https://liferay.com
 * SPDX-License-Identifier: LGPL-2.1-or-later OR LicenseRef-Liferay-DXP-EULA-2.0.0-2023-06
 */

package com.liferay.portal.k8s.agent.internal.environment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.liferay.petra.string.StringBundler;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironment;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironmentDetector;
import com.liferay.portal.k8s.agent.environment.KubernetesEnvironmentReason;
import com.liferay.portal.k8s.agent.environment.LiferayEnvironment;
import com.liferay.portal.k8s.agent.environment.LiferayEnvironmentCondition;
import com.liferay.portal.k8s.agent.environment.LiferayEnvironmentProvider;
import com.liferay.portal.k8s.agent.environment.OfflineActivationOutcome;
import com.liferay.portal.k8s.agent.environment.OfflineActivationOutcomeStatus;
import com.liferay.portal.k8s.agent.environment.OfflineActivationSubmission;
import com.liferay.portal.k8s.agent.environment.OfflineActivationSubmissionStatus;
import com.liferay.portal.k8s.agent.environment.OfflineActivationSubmitter;
import com.liferay.portal.kernel.lock.LockManager;
import com.liferay.portal.kernel.log.Log;
import com.liferay.portal.kernel.log.LogFactoryUtil;
import com.liferay.portal.kernel.util.GetterUtil;
import com.liferay.portal.kernel.util.StringUtil;
import com.liferay.portal.kernel.util.Time;
import com.liferay.portal.kernel.util.Validator;
import com.liferay.portal.kernel.uuid.PortalUUIDUtil;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;

import java.io.IOException;
import java.io.InputStream;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;

import java.security.MessageDigest;

import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;

/**
 * @author Brian Greenwald
 */
@Component(service = OfflineActivationSubmitter.class)
public class OfflineActivationSubmitterImpl
	implements OfflineActivationSubmitter {

	public OfflineActivationSubmitterImpl() {
		this(
			new KubernetesClientProvider(),
			System.getenv("LIFERAY_CONTAINER_OFFLINE_ACTIVATION_DIRECTORY"));
	}

	public OfflineActivationSubmitterImpl(
		KubernetesClientProvider kubernetesClientProvider,
		String offlineActivationDirectoryName) {

		_kubernetesClientProvider = kubernetesClientProvider;

		if (Validator.isNull(offlineActivationDirectoryName)) {
			_offlineActivationDirectoryPath = null;
		}
		else {
			_offlineActivationDirectoryPath = Paths.get(
				offlineActivationDirectoryName);
		}
	}

	@Override
	public OfflineActivationOutcome getOfflineActivationOutcome(
		String workflowName) {

		LiferayEnvironment liferayEnvironment =
			_liferayEnvironmentProvider.getLiferayEnvironment();

		if ((liferayEnvironment != null) && Validator.isNotNull(workflowName) &&
			Objects.equals(
				liferayEnvironment.getLastActivationRequest(), workflowName)) {

			LiferayEnvironmentCondition liferayEnvironmentCondition =
				liferayEnvironment.getLiferayEnvironmentCondition("Activated");

			if (liferayEnvironmentCondition != null) {
				String reason = liferayEnvironmentCondition.getReason();

				if (Objects.equals(reason, "Activated")) {
					return new OfflineActivationOutcome(
						liferayEnvironmentCondition.getMessage(),
						OfflineActivationOutcomeStatus.ACCEPTED, reason);
				}

				if (Objects.equals(reason, "AwaitingOfflineActivationBundle") ||
					Objects.equals(reason, "OfflineActivationBundleInvalid")) {

					return new OfflineActivationOutcome(
						liferayEnvironmentCondition.getMessage(),
						OfflineActivationOutcomeStatus.REJECTED, reason);
				}
			}
		}

		Map<?, ?> workflowStatus = ActivationWorkflowUtil.getWorkflowStatus(
			_kubernetesClientProvider, workflowName);

		Object phase = workflowStatus.get("phase");

		if (Objects.equals(phase, "Error") || Objects.equals(phase, "Failed")) {
			return new OfflineActivationOutcome(
				GetterUtil.getString(workflowStatus.get("message")),
				OfflineActivationOutcomeStatus.FAILED,
				GetterUtil.getString(phase));
		}

		return new OfflineActivationOutcome(
			null, OfflineActivationOutcomeStatus.PENDING, null);
	}

	@Override
	public boolean isAvailable() {
		if ((_offlineActivationDirectoryPath != null) &&
			Files.isDirectory(_offlineActivationDirectoryPath) &&
			Files.isWritable(_offlineActivationDirectoryPath)) {

			return true;
		}

		return false;
	}

	@Override
	public OfflineActivationSubmission submit(InputStream inputStream) {
		if (!isAvailable()) {
			return new OfflineActivationSubmission(
				null,
				OfflineActivationSubmissionStatus.
					OFFLINE_ACTIVATION_UNAVAILABLE,
				null);
		}

		KubernetesEnvironment kubernetesEnvironment =
			_kubernetesEnvironmentDetector.getKubernetesEnvironment();

		if (kubernetesEnvironment.getKubernetesEnvironmentReason() !=
				KubernetesEnvironmentReason.OPERATOR_VALID) {

			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE,
				null);
		}

		String namespace = _kubernetesClientProvider.getNamespace();

		if (namespace == null) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE,
				null);
		}

		_deleteStaleTemporaryFiles();

		Path temporaryPath = _offlineActivationDirectoryPath.resolve(
			StringBundler.concat(
				_FILE_NAME_PREFIX, PortalUUIDUtil.generate(),
				_FILE_NAME_SUFFIX_TEMPORARY));

		try {
			Files.copy(inputStream, temporaryPath);

			String message = _validate(temporaryPath);

			if (message != null) {
				return new OfflineActivationSubmission(
					message,
					OfflineActivationSubmissionStatus.
						INVALID_OFFLINE_ACTIVATION_BUNDLE,
					null);
			}

			String owner = PortalUUIDUtil.generate();

			ActivationWorkflowUtil.lock(
				OfflineActivationSubmitter.class.getName(), _lockManager,
				namespace, owner);

			try {
				return _submit(namespace, temporaryPath);
			}
			finally {
				_lockManager.unlock(
					OfflineActivationSubmitter.class.getName(), namespace,
					owner);
			}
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
				return new OfflineActivationSubmission(
					null, OfflineActivationSubmissionStatus.ACCESS_DENIED,
					null);
			}

			if (_log.isDebugEnabled()) {
				_log.debug(
					"Unable to submit the offline activation workflow with " +
						"status code " + code);
			}
		}
		catch (Exception exception) {
			if (_log.isDebugEnabled()) {
				_log.debug(
					"Unable to submit the offline activation workflow",
					exception);
			}
		}
		finally {
			_deleteIfExists(temporaryPath);
		}

		return new OfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.API_UNAVAILABLE, null);
	}

	@Deactivate
	protected void deactivate() {
		_kubernetesClientProvider.close();
	}

	private void _deleteIfExists(Path path) {
		try {
			Files.deleteIfExists(path);
		}
		catch (IOException ioException) {
			if (_log.isDebugEnabled()) {
				_log.debug(ioException);
			}
		}
	}

	private void _deleteOfflineActivationBundles(
		String offlineActivationBundleFileName) {

		try (DirectoryStream<Path> directoryStream = Files.newDirectoryStream(
				_offlineActivationDirectoryPath,
				_FILE_NAME_PREFIX + "*" +
					_FILE_NAME_SUFFIX_OFFLINE_ACTIVATION_BUNDLE)) {

			for (Path path : directoryStream) {
				if (Objects.equals(
						String.valueOf(path.getFileName()),
						offlineActivationBundleFileName)) {

					continue;
				}

				_deleteIfExists(path);
			}
		}
		catch (IOException ioException) {
			if (_log.isDebugEnabled()) {
				_log.debug(ioException);
			}
		}
	}

	private void _deleteStaleTemporaryFiles() {
		try (DirectoryStream<Path> directoryStream = Files.newDirectoryStream(
				_offlineActivationDirectoryPath,
				_FILE_NAME_PREFIX + "*" + _FILE_NAME_SUFFIX_TEMPORARY)) {

			long staleTime = System.currentTimeMillis() - Time.HOUR;

			for (Path path : directoryStream) {
				FileTime fileTime = Files.getLastModifiedTime(path);

				if (fileTime.toMillis() >= staleTime) {
					continue;
				}

				_deleteIfExists(path);
			}
		}
		catch (IOException ioException) {
			if (_log.isDebugEnabled()) {
				_log.debug(ioException);
			}
		}
	}

	private String _getSHA256Checksum(ZipEntry zipEntry, ZipFile zipFile)
		throws Exception {

		MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");

		try (InputStream inputStream = zipFile.getInputStream(zipEntry)) {
			byte[] bytes = new byte[8192];

			int length = 0;

			while ((length = inputStream.read(bytes)) != -1) {
				messageDigest.update(bytes, 0, length);
			}
		}

		return StringUtil.bytesToHexString(messageDigest.digest());
	}

	private OfflineActivationSubmission _submit(
			String namespace, Path temporaryPath)
		throws IOException {

		KubernetesClient kubernetesClient =
			_kubernetesClientProvider.getKubernetesClient();

		if (kubernetesClient == null) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE,
				null);
		}

		GenericKubernetesResource genericKubernetesResource =
			ActivationWorkflowUtil.getLiferayEnvironment(
				kubernetesClient, namespace);

		if (genericKubernetesResource == null) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE,
				null);
		}

		Map<String, Object> additionalProperties =
			genericKubernetesResource.getAdditionalProperties();

		Map<?, ?> status = ActivationWorkflowUtil.getMap(
			"status", additionalProperties);

		if (GetterUtil.getInteger(status.get("contractVersion")) < 2) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.OPERATOR_OUTDATED,
				null);
		}

		Map<?, ?> spec = ActivationWorkflowUtil.getMap(
			"spec", additionalProperties);

		if (!GetterUtil.getBoolean(spec.get("offline"))) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.ONLINE_ENVIRONMENT,
				null);
		}

		ObjectMeta objectMeta = genericKubernetesResource.getMetadata();

		String workflowTemplateName =
			ActivationWorkflowUtil.getWorkflowTemplateName(
				"licensing.liferay.com/offline-activation-workflow-template",
				"offline-activation-workflow-template", objectMeta);

		if (!ActivationWorkflowUtil.hasWorkflowTemplate(
				kubernetesClient, namespace, workflowTemplateName)) {

			return new OfflineActivationSubmission(
				null,
				OfflineActivationSubmissionStatus.WORKFLOW_TEMPLATE_MISSING,
				null);
		}

		String workflowName = ActivationWorkflowUtil.getUnfinishedWorkflowName(
			kubernetesClient, namespace, unfinishedWorkflowName -> true,
			workflowTemplateName);

		if (workflowName != null) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.IN_PROGRESS,
				workflowName);
		}

		_deleteOfflineActivationBundles(
			GetterUtil.getString(spec.get("offlineActivationBundle")));

		String offlineActivationBundleFileName = StringBundler.concat(
			_FILE_NAME_PREFIX, PortalUUIDUtil.generate(),
			_FILE_NAME_SUFFIX_OFFLINE_ACTIVATION_BUNDLE);

		Files.move(
			temporaryPath,
			_offlineActivationDirectoryPath.resolve(
				offlineActivationBundleFileName),
			StandardCopyOption.ATOMIC_MOVE);

		return new OfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.SUBMITTED,
			ActivationWorkflowUtil.createWorkflow(
				kubernetesClient, namespace,
				Arrays.asList(
					ActivationWorkflowUtil.getParameter(
						"liferay-environment-name", objectMeta.getName()),
					ActivationWorkflowUtil.getParameter(
						"offline-activation-bundle",
						offlineActivationBundleFileName)),
				workflowTemplateName));
	}

	private String _validate(Path path) throws Exception {
		try (ZipFile zipFile = new ZipFile(path.toFile())) {
			ZipEntry manifestZipEntry = zipFile.getEntry("manifest.json");

			if (manifestZipEntry == null) {
				return "The offline activation bundle does not contain " +
					"\"manifest.json\"";
			}

			Map<?, ?> manifest = null;

			try (InputStream inputStream = zipFile.getInputStream(
					manifestZipEntry)) {

				ObjectMapper objectMapper = Serialization.jsonMapper();

				manifest = objectMapper.readValue(inputStream, Map.class);
			}
			catch (JsonProcessingException jsonProcessingException) {
				if (_log.isDebugEnabled()) {
					_log.debug(jsonProcessingException);
				}

				return "\"manifest.json\" is not a JSON object";
			}

			if (manifest == null) {
				return "\"manifest.json\" is not a JSON object";
			}

			String licenseXML = GetterUtil.getString(
				manifest.get("licenseXML"));

			if (Validator.isBlank(licenseXML)) {
				return "\"manifest.json\" does not contain \"licenseXML\"";
			}

			try {
				Base64.Decoder decoder = Base64.getDecoder();

				decoder.decode(licenseXML);
			}
			catch (IllegalArgumentException illegalArgumentException) {
				if (_log.isDebugEnabled()) {
					_log.debug(illegalArgumentException);
				}

				return "\"licenseXML\" in \"manifest.json\" is not Base64";
			}

			Object addOns = manifest.get("add-ons");

			if (addOns == null) {
				return null;
			}

			if (!(addOns instanceof List)) {
				return "\"add-ons\" in \"manifest.json\" is not a list";
			}

			for (Object addOn : (List<?>)addOns) {
				if (!(addOn instanceof Map)) {
					return "\"add-ons\" in \"manifest.json\" contains an " +
						"entry that is not a JSON object";
				}

				Map<?, ?> addOnMap = (Map<?, ?>)addOn;

				String productId = GetterUtil.getString(
					addOnMap.get("productId"));

				if (Validator.isBlank(productId)) {
					return "\"add-ons\" in \"manifest.json\" contains an " +
						"entry without \"productId\"";
				}

				String addOnZipEntryName = StringBundler.concat(
					"add-ons/", productId, ".lpkg");

				ZipEntry addOnZipEntry = zipFile.getEntry(addOnZipEntryName);

				if (addOnZipEntry == null) {
					return StringBundler.concat(
						"The offline activation bundle does not contain \"",
						addOnZipEntryName, "\"");
				}

				String sha256Checksum = GetterUtil.getString(
					addOnMap.get("sha256Checksum"));

				if (Validator.isNotNull(sha256Checksum) &&
					!StringUtil.equalsIgnoreCase(
						sha256Checksum,
						_getSHA256Checksum(addOnZipEntry, zipFile))) {

					return StringBundler.concat(
						"The checksum of \"", addOnZipEntryName,
						"\" does not match \"manifest.json\"");
				}
			}

			return null;
		}
		catch (ZipException zipException) {
			if (_log.isDebugEnabled()) {
				_log.debug(zipException);
			}

			return "The offline activation bundle is not a ZIP archive";
		}
	}

	private static final String _FILE_NAME_PREFIX =
		"offline-activation-bundle-";

	private static final String _FILE_NAME_SUFFIX_OFFLINE_ACTIVATION_BUNDLE =
		".zip";

	private static final String _FILE_NAME_SUFFIX_TEMPORARY = ".tmp";

	private static final Log _log = LogFactoryUtil.getLog(
		OfflineActivationSubmitterImpl.class);

	private final KubernetesClientProvider _kubernetesClientProvider;

	@Reference
	private KubernetesEnvironmentDetector _kubernetesEnvironmentDetector;

	@Reference
	private LiferayEnvironmentProvider _liferayEnvironmentProvider;

	@Reference
	private LockManager _lockManager;

	private final Path _offlineActivationDirectoryPath;

}