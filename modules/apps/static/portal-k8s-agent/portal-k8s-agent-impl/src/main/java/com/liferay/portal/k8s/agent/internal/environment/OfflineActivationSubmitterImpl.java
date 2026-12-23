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
import com.liferay.portal.kernel.util.LocaleUtil;
import com.liferay.portal.kernel.util.StringUtil;
import com.liferay.portal.kernel.util.Time;
import com.liferay.portal.kernel.util.Validator;
import com.liferay.portal.kernel.uuid.PortalUUIDUtil;
import com.liferay.portal.kernel.xml.Document;
import com.liferay.portal.kernel.xml.DocumentException;
import com.liferay.portal.kernel.xml.Element;
import com.liferay.portal.kernel.xml.SAXReaderUtil;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;

import java.security.MessageDigest;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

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
				liferayEnvironment.getLastActivationWorkflowName(),
				workflowName)) {

			LiferayEnvironmentCondition liferayEnvironmentCondition =
				liferayEnvironment.getLiferayEnvironmentCondition("Activated");

			if (liferayEnvironmentCondition != null) {
				String reason = liferayEnvironmentCondition.getReason();

				if (Objects.equals(reason, "Activated")) {
					LiferayEnvironmentCondition
						licenseValidLiferayEnvironmentCondition =
							liferayEnvironment.getLiferayEnvironmentCondition(
								"LicenseValid");

					if ((licenseValidLiferayEnvironmentCondition != null) &&
						Objects.equals(
							licenseValidLiferayEnvironmentCondition.getStatus(),
							"False")) {

						return new OfflineActivationOutcome(
							licenseValidLiferayEnvironmentCondition.
								getMessage(),
							OfflineActivationOutcomeStatus.REJECTED,
							licenseValidLiferayEnvironmentCondition.
								getReason());
					}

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

		if (workflowStatus == null) {
			return new OfflineActivationOutcome(
				null, OfflineActivationOutcomeStatus.UNKNOWN, null);
		}

		Object phase = workflowStatus.get("phase");

		if (_isFailed(phase)) {
			return new OfflineActivationOutcome(
				_getFailureMessage(workflowStatus),
				OfflineActivationOutcomeStatus.FAILED,
				GetterUtil.getString(phase));
		}

		if (Objects.equals(phase, "Succeeded")) {
			return new OfflineActivationOutcome(
				null, OfflineActivationOutcomeStatus.ACCEPTED,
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
		catch (IOException ioException) {
			if (_log.isWarnEnabled()) {
				_log.warn(
					"Unable to store the offline activation bundle",
					ioException);
			}

			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.STORAGE_UNAVAILABLE,
				null);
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

	private String _getFailureMessage(Map<?, ?> workflowStatus) {
		Map<?, ?> nodes = ActivationWorkflowUtil.getMap(
			"nodes", workflowStatus);

		for (Object node : nodes.values()) {
			if (!(node instanceof Map)) {
				continue;
			}

			Map<?, ?> nodeMap = (Map<?, ?>)node;

			if (!Objects.equals(nodeMap.get("type"), "Pod") ||
				!_isFailed(nodeMap.get("phase"))) {

				continue;
			}

			String message = GetterUtil.getString(nodeMap.get("message"));

			if (Validator.isNotNull(message)) {
				return message;
			}
		}

		return GetterUtil.getString(workflowStatus.get("message"));
	}

	private Element _getLicenseElement(Element rootElement) {
		for (Element licenseElement : rootElement.elements("license")) {
			String licenseType = licenseElement.elementText("license-type");

			if (Objects.equals(licenseType, "developer") ||
				Objects.equals(licenseType, "virtual-cluster")) {

				return licenseElement;
			}
		}

		return null;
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

	private boolean _isFailed(Object phase) {
		if (Objects.equals(phase, "Error") || Objects.equals(phase, "Failed")) {
			return true;
		}

		return false;
	}

	private Map<?, ?> _readManifest(ZipEntry zipEntry, ZipFile zipFile)
		throws IOException {

		try (InputStream inputStream = zipFile.getInputStream(zipEntry)) {
			ObjectMapper objectMapper = Serialization.jsonMapper();

			return objectMapper.readValue(inputStream, Map.class);
		}
	}

	private OfflineActivationSubmission _submit(
			String namespace, Path temporaryPath)
		throws Exception {

		KubernetesClient kubernetesClient =
			_kubernetesClientProvider.getKubernetesClient();

		if (kubernetesClient == null) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE,
				null);
		}

		GenericKubernetesResource genericKubernetesResource =
			ActivationWorkflowUtil.
				getLiferayEnvironmentGenericKubernetesResource(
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

		String message = _validateLicense(
			GetterUtil.getString(status.get("environmentId")), temporaryPath);

		if (message != null) {
			return new OfflineActivationSubmission(
				message,
				OfflineActivationSubmissionStatus.
					INVALID_OFFLINE_ACTIVATION_BUNDLE,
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

		String unfinishedWorkflowName =
			ActivationWorkflowUtil.getUnfinishedWorkflowName(
				kubernetesClient, namespace, workflowName -> true,
				workflowTemplateName);

		if (unfinishedWorkflowName != null) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.IN_PROGRESS,
				unfinishedWorkflowName);
		}

		genericKubernetesResource =
			ActivationWorkflowUtil.
				getLiferayEnvironmentGenericKubernetesResource(
					kubernetesClient, namespace);

		if (genericKubernetesResource == null) {
			return new OfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE,
				null);
		}

		spec = ActivationWorkflowUtil.getMap(
			"spec", genericKubernetesResource.getAdditionalProperties());

		_deleteOfflineActivationBundles(
			GetterUtil.getString(spec.get("offlineActivationBundle")));

		String offlineActivationBundleFileName = StringBundler.concat(
			_FILE_NAME_PREFIX, PortalUUIDUtil.generate(),
			_FILE_NAME_SUFFIX_OFFLINE_ACTIVATION_BUNDLE);

		Files.setPosixFilePermissions(
			temporaryPath, PosixFilePermissions.fromString("rw-r--r--"));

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

			try {
				manifest = _readManifest(manifestZipEntry, zipFile);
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

				if (Validator.isBlank(sha256Checksum)) {
					return "\"add-ons\" in \"manifest.json\" contains an " +
						"entry without \"sha256Checksum\"";
				}

				if (!Objects.equals(
						sha256Checksum,
						_getSHA256Checksum(addOnZipEntry, zipFile))) {

					return StringBundler.concat(
						"The checksum of \"", addOnZipEntryName,
						"\" does not match \"manifest.json\"");
				}
			}

			return null;
		}
		catch (EOFException eofException) {
			if (_log.isDebugEnabled()) {
				_log.debug(eofException);
			}

			return "The offline activation bundle is truncated";
		}
		catch (ZipException zipException) {
			if (_log.isDebugEnabled()) {
				_log.debug(zipException);
			}

			return "The offline activation bundle is not a ZIP archive";
		}
	}

	private String _validateLicense(String environmentId, Path path)
		throws Exception {

		Map<?, ?> manifest = null;

		try (ZipFile zipFile = new ZipFile(path.toFile())) {
			manifest = _readManifest(
				zipFile.getEntry("manifest.json"), zipFile);
		}

		Object maxClusterNodes = manifest.get("maxClusterNodes");

		if (!(maxClusterNodes instanceof Integer) ||
			((Integer)maxClusterNodes < 1)) {

			return "\"maxClusterNodes\" in \"manifest.json\" is not a " +
				"positive integer";
		}

		Element licenseElement = null;

		try {
			Base64.Decoder decoder = Base64.getDecoder();

			Document document = SAXReaderUtil.read(
				new String(
					decoder.decode(
						GetterUtil.getString(manifest.get("licenseXML"))),
					StandardCharsets.UTF_8));

			licenseElement = _getLicenseElement(document.getRootElement());
		}
		catch (DocumentException documentException) {
			if (_log.isDebugEnabled()) {
				_log.debug(documentException);
			}

			return "\"licenseXML\" in \"manifest.json\" is not XML";
		}

		if (licenseElement == null) {
			return "\"licenseXML\" in \"manifest.json\" does not contain a " +
				"DXP license";
		}

		String owner = licenseElement.elementText("owner");

		if (!Objects.equals(owner, environmentId)) {
			return StringBundler.concat(
				"The license was issued for the environment \"", owner,
				"\" instead of \"", environmentId, "\"");
		}

		String expirationDate = GetterUtil.getString(
			licenseElement.elementText("expiration-date"));

		try {
			ZonedDateTime zonedDateTime = ZonedDateTime.parse(
				expirationDate, _dateTimeFormatter);

			if (zonedDateTime.isBefore(ZonedDateTime.now())) {
				return "The license expired on " + expirationDate;
			}
		}
		catch (DateTimeParseException dateTimeParseException) {
			if (_log.isDebugEnabled()) {
				_log.debug(dateTimeParseException);
			}

			return StringBundler.concat(
				"The license has the invalid expiration date \"",
				expirationDate, "\"");
		}

		return null;
	}

	private static final String _FILE_NAME_PREFIX =
		"offline-activation-bundle-";

	private static final String _FILE_NAME_SUFFIX_OFFLINE_ACTIVATION_BUNDLE =
		".zip";

	private static final String _FILE_NAME_SUFFIX_TEMPORARY = ".tmp";

	private static final Log _log = LogFactoryUtil.getLog(
		OfflineActivationSubmitterImpl.class);

	private static final DateTimeFormatter _dateTimeFormatter =
		DateTimeFormatter.ofPattern(
			"EEEE, MMMM d, yyyy h:mm:ss a zzz", LocaleUtil.US);

	private final KubernetesClientProvider _kubernetesClientProvider;

	@Reference
	private KubernetesEnvironmentDetector _kubernetesEnvironmentDetector;

	@Reference
	private LiferayEnvironmentProvider _liferayEnvironmentProvider;

	@Reference
	private LockManager _lockManager;

	private final Path _offlineActivationDirectoryPath;

}