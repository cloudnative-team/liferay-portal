/**
 * SPDX-FileCopyrightText: (c) 2026 Liferay, Inc. https://liferay.com
 * SPDX-License-Identifier: LGPL-2.1-or-later OR LicenseRef-Liferay-DXP-EULA-2.0.0-2023-06
 */

package com.liferay.portal.k8s.agent.internal.environment;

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
import com.liferay.portal.kernel.lock.Lock;
import com.liferay.portal.kernel.lock.LockManager;
import com.liferay.portal.kernel.security.xml.SecureXMLFactoryProviderUtil;
import com.liferay.portal.kernel.test.ReflectionTestUtil;
import com.liferay.portal.kernel.test.util.RandomTestUtil;
import com.liferay.portal.kernel.util.HashMapBuilder;
import com.liferay.portal.kernel.util.LinkedHashMapBuilder;
import com.liferay.portal.kernel.util.ListUtil;
import com.liferay.portal.kernel.util.StringUtil;
import com.liferay.portal.kernel.util.Time;
import com.liferay.portal.kernel.xml.SAXReaderUtil;
import com.liferay.portal.security.xml.SecureXMLFactoryProviderImpl;
import com.liferay.portal.test.log.LogCapture;
import com.liferay.portal.test.log.LogEntry;
import com.liferay.portal.test.log.LoggerTestUtil;
import com.liferay.portal.test.rule.LiferayUnitTestRule;
import com.liferay.portal.xml.SAXReaderImpl;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.Context;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;

import java.net.InetAddress;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;

import java.security.MessageDigest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;

import okio.Buffer;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * @author Brian Greenwald
 */
public class OfflineActivationSubmitterImplTest {

	@ClassRule
	@Rule
	public static final LiferayUnitTestRule liferayUnitTestRule =
		LiferayUnitTestRule.INSTANCE;

	@Before
	public void setUp() throws Exception {
		SAXReaderUtil saxReaderUtil = new SAXReaderUtil();

		SAXReaderImpl saxReaderImpl = new SAXReaderImpl();

		saxReaderImpl.setSecure(true);

		saxReaderUtil.setSAXReader(saxReaderImpl);

		SecureXMLFactoryProviderUtil secureXMLFactoryProviderUtil =
			new SecureXMLFactoryProviderUtil();

		secureXMLFactoryProviderUtil.setSecureXMLFactoryProvider(
			new SecureXMLFactoryProviderImpl());

		MockWebServer mockWebServer = new MockWebServer();

		InetAddress inetAddress = InetAddress.getLoopbackAddress();

		HeldCertificate heldCertificate = new HeldCertificate.Builder(
		).addSubjectAlternativeName(
			inetAddress.getHostAddress()
		).addSubjectAlternativeName(
			inetAddress.getHostName()
		).build();

		HandshakeCertificates handshakeCertificates =
			new HandshakeCertificates.Builder(
			).heldCertificate(
				heldCertificate
			).build();

		mockWebServer.useHttps(handshakeCertificates.sslSocketFactory(), false);

		_kubernetesMockServer = new KubernetesMockServer(
			new Context(), mockWebServer, new HashMap<>(), false);

		_kubernetesMockServer.init(inetAddress, 0);

		File serviceAccountFile = temporaryFolder.newFolder();

		Path serviceAccountPath = serviceAccountFile.toPath();

		String certificatePem = heldCertificate.certificatePem();

		Files.write(
			serviceAccountPath.resolve("ca.crt"), certificatePem.getBytes());

		Files.write(
			serviceAccountPath.resolve("namespace"), _NAMESPACE.getBytes());

		String token = RandomTestUtil.randomString();

		Files.write(serviceAccountPath.resolve("token"), token.getBytes());

		_kubernetesClientProvider = new KubernetesClientProvider(
			HashMapBuilder.put(
				"KUBERNETES_SERVICE_HOST", _kubernetesMockServer.getHostName()
			).put(
				"KUBERNETES_SERVICE_PORT",
				String.valueOf(_kubernetesMockServer.getPort())
			).build(),
			serviceAccountPath);

		File offlineActivationDirectoryFile = temporaryFolder.newFolder();

		_offlineActivationDirectoryPath =
			offlineActivationDirectoryFile.toPath();

		_offlineActivationSubmitterImpl = _createOfflineActivationSubmitterImpl(
			String.valueOf(_offlineActivationDirectoryPath));

		Mockito.when(
			_lockManager.lock(
				Mockito.anyString(), Mockito.anyString(),
				Mockito.nullable(String.class), Mockito.anyString())
		).thenAnswer(
			invocation -> _createLock(invocation.getArgument(3))
		);
	}

	@After
	public void tearDown() {
		_kubernetesClientProvider.close();

		_kubernetesMockServer.destroy();
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenActivationIsAccepted() {
		String message = RandomTestUtil.randomString();
		String workflowName = RandomTestUtil.randomString();

		_liferayEnvironment = _createLiferayEnvironment(
			new Date(), workflowName,
			new LiferayEnvironmentCondition(
				new Date(), message, "Activated", RandomTestUtil.randomString(),
				"Activated"),
			new LiferayEnvironmentCondition(
				new Date(), RandomTestUtil.randomString(), "Valid", "True",
				"LicenseValid"));

		_assertOfflineActivationOutcome(
			message, OfflineActivationOutcomeStatus.ACCEPTED, "Activated",
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));

		Assert.assertEquals(0, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenActivationIsFromAnotherWorkflow() {
		String workflowName = RandomTestUtil.randomString();

		_liferayEnvironment = _createLiferayEnvironment(
			new Date(), RandomTestUtil.randomString(),
			new LiferayEnvironmentCondition(
				new Date(), RandomTestUtil.randomString(), "Activated",
				RandomTestUtil.randomString(), "Activated"));

		_expectWorkflow(
			200,
			Serialization.asJson(
				_createWorkflow(
					workflowName,
					Collections.singletonMap(
						"phase", RandomTestUtil.randomString()),
					RandomTestUtil.randomString())),
			workflowName);

		_assertOfflineActivationOutcome(
			null, OfflineActivationOutcomeStatus.PENDING, null,
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));

		Assert.assertEquals(1, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenActivationIsRejected() {
		_testGetOfflineActivationOutcomeWhenActivationIsRejected(
			"AwaitingOfflineActivationBundle");
		_testGetOfflineActivationOutcomeWhenActivationIsRejected(
			"OfflineActivationBundleInvalid");

		Assert.assertEquals(0, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenLicenseIsInvalid() {
		String message = RandomTestUtil.randomString();
		String reason = RandomTestUtil.randomString();
		String workflowName = RandomTestUtil.randomString();

		_liferayEnvironment = _createLiferayEnvironment(
			new Date(), workflowName,
			new LiferayEnvironmentCondition(
				new Date(), RandomTestUtil.randomString(), "Activated", "True",
				"Activated"),
			new LiferayEnvironmentCondition(
				new Date(), message, reason, "False", "LicenseValid"));

		_assertOfflineActivationOutcome(
			message, OfflineActivationOutcomeStatus.REJECTED, reason,
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));

		Assert.assertEquals(0, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenWorkflowFails() {
		String message = RandomTestUtil.randomString();

		_testGetOfflineActivationOutcomeWhenWorkflowFails(
			message,
			LinkedHashMapBuilder.<String, Object>put(
				RandomTestUtil.randomString(),
				_createNode(RandomTestUtil.randomString(), "Failed", "Steps")
			).put(
				RandomTestUtil.randomString(),
				_createNode(RandomTestUtil.randomString(), "Succeeded", "Pod")
			).put(
				RandomTestUtil.randomString(),
				_createNode(message, "Failed", "Pod")
			).build(),
			RandomTestUtil.randomString());

		_testGetOfflineActivationOutcomeWhenWorkflowFails(
			message, null, message);
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenWorkflowIsMissing() {
		String workflowName = RandomTestUtil.randomString();

		_expectWorkflow(404, _toStatusJSON(404), workflowName);

		_assertOfflineActivationOutcome(
			null, OfflineActivationOutcomeStatus.UNKNOWN, null,
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenWorkflowIsUnreadable() {
		String workflowName = RandomTestUtil.randomString();

		_expectWorkflow(500, _toStatusJSON(500), workflowName);

		_assertOfflineActivationOutcome(
			null, OfflineActivationOutcomeStatus.PENDING, null,
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));
	}

	@Test
	public void testGetOfflineActivationOutcomeWhenWorkflowSucceeds() {
		String workflowName = RandomTestUtil.randomString();

		_liferayEnvironment = _createLiferayEnvironment(
			new Date(), RandomTestUtil.randomString());

		_expectWorkflow(
			200,
			Serialization.asJson(
				_createWorkflow(
					workflowName,
					Collections.singletonMap("phase", "Succeeded"),
					RandomTestUtil.randomString())),
			workflowName);

		_assertOfflineActivationOutcome(
			null, OfflineActivationOutcomeStatus.ACCEPTED, "Succeeded",
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));
	}

	@Test
	public void testIsAvailable() {
		Assert.assertTrue(_offlineActivationSubmitterImpl.isAvailable());

		// The directory is missing

		OfflineActivationSubmitterImpl offlineActivationSubmitterImpl =
			_createOfflineActivationSubmitterImpl(
				String.valueOf(
					_offlineActivationDirectoryPath.resolve(
						RandomTestUtil.randomString())));

		Assert.assertFalse(offlineActivationSubmitterImpl.isAvailable());

		// The environment variable is unset

		offlineActivationSubmitterImpl = _createOfflineActivationSubmitterImpl(
			null);

		Assert.assertFalse(offlineActivationSubmitterImpl.isAvailable());
	}

	@Test
	public void testSubmit() throws Exception {
		byte[] activeOfflineActivationBundleBytes =
			RandomTestUtil.randomBytes();
		String activeOfflineActivationBundleFileName =
			_getOfflineActivationBundleFileName();

		Files.write(
			_offlineActivationDirectoryPath.resolve(
				activeOfflineActivationBundleFileName),
			activeOfflineActivationBundleBytes);

		String rejectedOfflineActivationBundleFileName =
			_getOfflineActivationBundleFileName();

		Files.write(
			_offlineActivationDirectoryPath.resolve(
				rejectedOfflineActivationBundleFileName),
			RandomTestUtil.randomBytes());

		String fileName = RandomTestUtil.randomString();

		Files.write(
			_offlineActivationDirectoryPath.resolve(fileName),
			RandomTestUtil.randomBytes());

		String liferayEnvironmentName = RandomTestUtil.randomString();

		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 2, null, liferayEnvironmentName,
			HashMapBuilder.<String, Object>put(
				"offline", true
			).put(
				"offlineActivationBundle",
				rejectedOfflineActivationBundleFileName
			).build());
		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 2, null, liferayEnvironmentName,
			HashMapBuilder.<String, Object>put(
				"offline", true
			).put(
				"offlineActivationBundle", activeOfflineActivationBundleFileName
			).build());

		_expectWorkflowTemplate(200, "offline-activation-workflow-template");
		_expectWorkflowList(
			_createWorkflow(
				RandomTestUtil.randomString(), null,
				RandomTestUtil.randomString()));

		String workflowName = RandomTestUtil.randomString();

		_expectWorkflowCreate(
			201,
			Serialization.asJson(
				_createWorkflow(
					workflowName, null,
					"offline-activation-workflow-template")));

		byte[] offlineActivationBundleBytes = _createOfflineActivationBundle(
			RandomTestUtil.randomString());

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.SUBMITTED, workflowName,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(offlineActivationBundleBytes)));

		String offlineActivationBundleFileName = _assertWorkflowCreateRequest(
			liferayEnvironmentName, "offline-activation-workflow-template");

		Assert.assertArrayEquals(
			activeOfflineActivationBundleBytes,
			Files.readAllBytes(
				_offlineActivationDirectoryPath.resolve(
					activeOfflineActivationBundleFileName)));
		Assert.assertArrayEquals(
			offlineActivationBundleBytes,
			Files.readAllBytes(
				_offlineActivationDirectoryPath.resolve(
					offlineActivationBundleFileName)));
		Assert.assertEquals(
			PosixFilePermissions.fromString("rw-r--r--"),
			Files.getPosixFilePermissions(
				_offlineActivationDirectoryPath.resolve(
					offlineActivationBundleFileName)));
		Assert.assertEquals(
			ListUtil.sort(
				Arrays.asList(
					activeOfflineActivationBundleFileName, fileName,
					offlineActivationBundleFileName)),
			_getFileNames());
		Assert.assertEquals(5, _kubernetesMockServer.getRequestCount());

		_assertLockReleased();
	}

	@Test
	public void testSubmitWhenAPIIsUnavailable() throws Exception {
		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 2, null, RandomTestUtil.randomString(),
			Collections.singletonMap("offline", true));
		_expectWorkflowTemplate(200, "offline-activation-workflow-template");
		_expectWorkflowList();
		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 2, null, RandomTestUtil.randomString(),
			Collections.singletonMap("offline", true));
		_expectWorkflowCreate(500, _toStatusJSON(500));

		try (LogCapture logCapture = LoggerTestUtil.configureLog4JLogger(
				OfflineActivationSubmitterImpl.class.getName(),
				LoggerTestUtil.DEBUG)) {

			_assertOfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.API_UNAVAILABLE, null,
				_offlineActivationSubmitterImpl.submit(
					new ByteArrayInputStream(
						_createOfflineActivationBundle())));

			List<LogEntry> logEntries = logCapture.getLogEntries();

			LogEntry logEntry = logEntries.get(0);

			Assert.assertEquals(
				"Unable to submit the offline activation workflow with " +
					"status code 500",
				logEntry.getMessage());

			Assert.assertEquals(logEntries.toString(), 1, logEntries.size());
		}

		_assertLockReleased();
	}

	@Test
	public void testSubmitWhenAccessIsDenied() throws Exception {
		_expectLiferayEnvironmentList(403, _toStatusJSON(403));

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.ACCESS_DENIED, null,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(Collections.emptyList(), _getFileNames());

		_assertLockReleased();
	}

	@Test
	public void testSubmitWhenEnvironmentIsOnline() throws Exception {
		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 2, null, RandomTestUtil.randomString(),
			null);

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.ONLINE_ENVIRONMENT, null,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(Collections.emptyList(), _getFileNames());
		Assert.assertEquals(1, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testSubmitWhenLicenseIsInvalid() throws Exception {
		String owner = RandomTestUtil.randomString();

		_testSubmitWhenLicenseIsInvalid(
			StringBundler.concat(
				"The license was issued for the environment \"", owner,
				"\" instead of \"", _ENVIRONMENT_ID, "\""),
			_createLicenseXML(_EXPIRATION_DATE, "virtual-cluster", owner), 1);

		_testSubmitWhenLicenseIsInvalid(
			"The license expired on Thursday, January 2, 2020 12:00:00 AM GMT",
			_createLicenseXML(
				"Thursday, January 2, 2020 12:00:00 AM GMT", "developer",
				_ENVIRONMENT_ID),
			1);
		_testSubmitWhenLicenseIsInvalid(
			"The license has the invalid expiration date \"2020-01-02\"",
			_createLicenseXML("2020-01-02", "developer", _ENVIRONMENT_ID), 1);
		_testSubmitWhenLicenseIsInvalid(
			"\"licenseXML\" in \"manifest.json\" does not contain a DXP " +
				"license",
			_createLicenseXML(_EXPIRATION_DATE, "enterprise", _ENVIRONMENT_ID),
			1);
		_testSubmitWhenLicenseIsInvalid(
			"\"licenseXML\" in \"manifest.json\" is not XML",
			_toBase64(RandomTestUtil.randomString()), 1);
		_testSubmitWhenLicenseIsInvalid(
			"\"maxClusterNodes\" in \"manifest.json\" is not a positive " +
				"integer",
			_createLicenseXML(
				_EXPIRATION_DATE, "virtual-cluster", _ENVIRONMENT_ID),
			0);
		_testSubmitWhenLicenseIsInvalid(
			"\"maxClusterNodes\" in \"manifest.json\" is not a positive " +
				"integer",
			_createLicenseXML(
				_EXPIRATION_DATE, "virtual-cluster", _ENVIRONMENT_ID),
			null);

		Assert.assertEquals(7, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testSubmitWhenLiferayEnvironmentIsMissing() throws Exception {
		_expectLiferayEnvironmentList(
			200, Serialization.asJson(new GenericKubernetesResourceList()));

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(Collections.emptyList(), _getFileNames());
	}

	@Test
	public void testSubmitWhenOfflineActivationBundleIsInvalid()
		throws Exception {

		byte[] offlineActivationBundleBytes = RandomTestUtil.randomBytes();
		String offlineActivationBundleFileName =
			_getOfflineActivationBundleFileName();

		Files.write(
			_offlineActivationDirectoryPath.resolve(
				offlineActivationBundleFileName),
			offlineActivationBundleBytes);

		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"The offline activation bundle does not contain \"manifest.json\"",
			_createZip(
				Collections.singletonMap(
					RandomTestUtil.randomString(),
					RandomTestUtil.randomBytes())));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"The offline activation bundle is not a ZIP archive",
			RandomTestUtil.randomBytes());
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"The offline activation bundle is truncated",
			_truncateZipEntry(
				_createZip(
					Collections.singletonMap(
						"manifest.json",
						_toJSONBytes(
							Collections.singletonMap(
								"licenseXML", _LICENSE_XML))))));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"\"add-ons\" in \"manifest.json\" contains an entry without " +
				"\"productId\"",
			_createZip(
				Collections.singletonMap(
					"manifest.json",
					_toManifestJSONBytes(
						Collections.singletonMap(
							"productName", RandomTestUtil.randomString())))));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"\"add-ons\" in \"manifest.json\" is not a list",
			_createZip(
				Collections.singletonMap(
					"manifest.json",
					_toJSONBytes(
						HashMapBuilder.<String, Object>put(
							"add-ons", RandomTestUtil.randomString()
						).put(
							"licenseXML", _LICENSE_XML
						).build()))));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"\"licenseXML\" in \"manifest.json\" is not Base64",
			_createZip(
				Collections.singletonMap(
					"manifest.json",
					_toJSONBytes(
						Collections.singletonMap("licenseXML", "%")))));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"\"manifest.json\" does not contain \"licenseXML\"",
			_createZip(
				Collections.singletonMap(
					"manifest.json",
					_toJSONBytes(Collections.singletonMap("add-ons", null)))));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"\"manifest.json\" is not a JSON object",
			_createZip(
				Collections.singletonMap(
					"manifest.json", "[]".getBytes(StandardCharsets.UTF_8))));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"\"manifest.json\" is not a JSON object",
			_createZip(
				Collections.singletonMap(
					"manifest.json", RandomTestUtil.randomBytes())));

		byte[] addOnBytes = RandomTestUtil.randomBytes();
		String productId = RandomTestUtil.randomString();

		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"\"add-ons\" in \"manifest.json\" contains an entry without " +
				"\"sha256Checksum\"",
			_createZip(
				LinkedHashMapBuilder.<String, byte[]>put(
					"add-ons/" + productId + ".lpkg", addOnBytes
				).put(
					"manifest.json",
					_toManifestJSONBytes(
						Collections.singletonMap("productId", productId))
				).build()));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			StringBundler.concat(
				"The checksum of \"add-ons/", productId,
				".lpkg\" does not match \"manifest.json\""),
			_createZip(
				LinkedHashMapBuilder.<String, byte[]>put(
					"add-ons/" + productId + ".lpkg", addOnBytes
				).put(
					"manifest.json",
					_toManifestJSONBytes(
						HashMapBuilder.<String, Object>put(
							"productId", productId
						).put(
							"sha256Checksum",
							StringUtil.toUpperCase(
								_getSHA256Checksum(addOnBytes))
						).build())
				).build()));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			StringBundler.concat(
				"The checksum of \"add-ons/", productId,
				".lpkg\" does not match \"manifest.json\""),
			_createZip(
				LinkedHashMapBuilder.<String, byte[]>put(
					"add-ons/" + productId + ".lpkg", addOnBytes
				).put(
					"manifest.json",
					_toManifestJSONBytes(
						HashMapBuilder.<String, Object>put(
							"productId", productId
						).put(
							"sha256Checksum",
							_getSHA256Checksum(RandomTestUtil.randomBytes())
						).build())
				).build()));
		_testSubmitWhenOfflineActivationBundleIsInvalid(
			StringBundler.concat(
				"The offline activation bundle does not contain \"add-ons/",
				productId, ".lpkg\""),
			_createZip(
				Collections.singletonMap(
					"manifest.json",
					_toManifestJSONBytes(
						Collections.singletonMap("productId", productId)))));

		Assert.assertArrayEquals(
			offlineActivationBundleBytes,
			Files.readAllBytes(
				_offlineActivationDirectoryPath.resolve(
					offlineActivationBundleFileName)));
		Assert.assertEquals(
			Collections.singletonList(offlineActivationBundleFileName),
			_getFileNames());
		Assert.assertEquals(0, _kubernetesMockServer.getRequestCount());

		Mockito.verifyNoInteractions(_lockManager);
	}

	@Test
	public void testSubmitWhenOfflineActivationDirectoryIsUnavailable() {
		_kubernetesEnvironmentReason =
			KubernetesEnvironmentReason.OPERATOR_UNRESPONSIVE;

		OfflineActivationSubmitterImpl
			nullDirectoryOfflineActivationSubmitterImpl =
				_createOfflineActivationSubmitterImpl(null);

		InputStream inputStream = new InputStream() {

			@Override
			public int read() {
				throw new AssertionError();
			}

		};

		_assertOfflineActivationSubmission(
			null,
			OfflineActivationSubmissionStatus.OFFLINE_ACTIVATION_UNAVAILABLE,
			null,
			nullDirectoryOfflineActivationSubmitterImpl.submit(inputStream));

		OfflineActivationSubmitterImpl
			missingDirectoryOfflineActivationSubmitterImpl =
				_createOfflineActivationSubmitterImpl(
					String.valueOf(
						_offlineActivationDirectoryPath.resolve(
							RandomTestUtil.randomString())));

		_assertOfflineActivationSubmission(
			null,
			OfflineActivationSubmissionStatus.OFFLINE_ACTIVATION_UNAVAILABLE,
			null,
			missingDirectoryOfflineActivationSubmitterImpl.submit(inputStream));

		Assert.assertEquals(0, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testSubmitWhenOperatorIsOutdated() throws Exception {
		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 1, null, RandomTestUtil.randomString(),
			Collections.singletonMap("offline", true));

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.OPERATOR_OUTDATED, null,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(Collections.emptyList(), _getFileNames());
		Assert.assertEquals(1, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testSubmitWhenOperatorIsUnavailable() throws Exception {
		_kubernetesEnvironmentReason =
			KubernetesEnvironmentReason.OPERATOR_UNRESPONSIVE;

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.OPERATOR_UNAVAILABLE, null,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(Collections.emptyList(), _getFileNames());
		Assert.assertEquals(0, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testSubmitWhenStorageIsUnavailable() throws Exception {
		try (LogCapture logCapture = LoggerTestUtil.configureLog4JLogger(
				OfflineActivationSubmitterImpl.class.getName(),
				LoggerTestUtil.WARN)) {

			IOException ioException = new IOException();

			_assertOfflineActivationSubmission(
				null, OfflineActivationSubmissionStatus.STORAGE_UNAVAILABLE,
				null,
				_offlineActivationSubmitterImpl.submit(
					new InputStream() {

						@Override
						public int read() throws IOException {
							throw ioException;
						}

					}));

			List<LogEntry> logEntries = logCapture.getLogEntries();

			LogEntry logEntry = logEntries.get(0);

			Assert.assertEquals(
				"Unable to store the offline activation bundle",
				logEntry.getMessage());
			Assert.assertSame(ioException, logEntry.getThrowable());

			Assert.assertEquals(logEntries.toString(), 1, logEntries.size());
		}

		Assert.assertEquals(Collections.emptyList(), _getFileNames());
	}

	@Test
	public void testSubmitWhenTemporaryFileIsStale() throws Exception {
		Path recentTemporaryPath = _offlineActivationDirectoryPath.resolve(
			"offline-activation-bundle-" + RandomTestUtil.randomString() +
				".tmp");

		Files.write(recentTemporaryPath, RandomTestUtil.randomBytes());

		Path staleTemporaryPath = _offlineActivationDirectoryPath.resolve(
			"offline-activation-bundle-" + RandomTestUtil.randomString() +
				".tmp");

		Files.write(staleTemporaryPath, RandomTestUtil.randomBytes());

		Files.setLastModifiedTime(
			staleTemporaryPath,
			FileTime.fromMillis(System.currentTimeMillis() - (Time.HOUR * 2)));

		_testSubmitWhenOfflineActivationBundleIsInvalid(
			"The offline activation bundle is not a ZIP archive",
			RandomTestUtil.randomBytes());

		Assert.assertTrue(Files.exists(recentTemporaryPath));
		Assert.assertFalse(Files.exists(staleTemporaryPath));
	}

	@Test
	public void testSubmitWhenWorkflowIsInProgress() throws Exception {
		String offlineActivationBundleFileName =
			_getOfflineActivationBundleFileName();

		Files.write(
			_offlineActivationDirectoryPath.resolve(
				offlineActivationBundleFileName),
			RandomTestUtil.randomBytes());

		String answeredWorkflowName = RandomTestUtil.randomString();

		Map<String, Object> status = HashMapBuilder.<String, Object>put(
			"contractVersion", 2
		).put(
			"environmentId", _ENVIRONMENT_ID
		).put(
			"lastActivationWorkflowName", answeredWorkflowName
		).build();

		_expectLiferayEnvironmentList(
			Collections.emptyMap(), RandomTestUtil.randomString(),
			Collections.singletonMap("offline", true), status);

		_expectWorkflowTemplate(200, "offline-activation-workflow-template");

		String workflowName = RandomTestUtil.randomString();

		_expectWorkflowList(
			_createWorkflow(
				RandomTestUtil.randomString(), null,
				RandomTestUtil.randomString()),
			_createWorkflow(
				workflowName, null, "offline-activation-workflow-template"));

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.IN_PROGRESS, workflowName,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(
			Collections.singletonList(offlineActivationBundleFileName),
			_getFileNames());
		Assert.assertEquals(3, _kubernetesMockServer.getRequestCount());

		// The answered workflow is in progress

		_expectLiferayEnvironmentList(
			Collections.emptyMap(), RandomTestUtil.randomString(),
			Collections.singletonMap("offline", true), status);

		_expectWorkflowTemplate(200, "offline-activation-workflow-template");
		_expectWorkflowList(
			_createWorkflow(
				answeredWorkflowName, null,
				"offline-activation-workflow-template"));

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.IN_PROGRESS,
			answeredWorkflowName,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(
			Collections.singletonList(offlineActivationBundleFileName),
			_getFileNames());
		Assert.assertEquals(6, _kubernetesMockServer.getRequestCount());
	}

	@Test
	public void testSubmitWhenWorkflowTemplateIsAnnotated() throws Exception {
		String liferayEnvironmentName = RandomTestUtil.randomString();
		String workflowName = RandomTestUtil.randomString();
		String workflowTemplateName = StringUtil.toLowerCase(
			RandomTestUtil.randomString());

		_expectLiferayEnvironmentList(
			Collections.singletonMap(
				"licensing.liferay.com/offline-activation-workflow-template",
				workflowTemplateName),
			2, null, liferayEnvironmentName,
			Collections.singletonMap("offline", true));
		_expectLiferayEnvironmentList(
			Collections.singletonMap(
				"licensing.liferay.com/offline-activation-workflow-template",
				workflowTemplateName),
			2, null, liferayEnvironmentName,
			Collections.singletonMap("offline", true));
		_expectWorkflowTemplate(200, workflowTemplateName);

		_expectWorkflowList(
			_createWorkflow(
				RandomTestUtil.randomString(), null,
				"offline-activation-workflow-template"));
		_expectWorkflowCreate(
			201,
			Serialization.asJson(
				_createWorkflow(workflowName, null, workflowTemplateName)));

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.SUBMITTED, workflowName,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		_assertWorkflowCreateRequest(
			liferayEnvironmentName, workflowTemplateName);
	}

	@Test
	public void testSubmitWhenWorkflowTemplateIsMissing() throws Exception {
		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 2, null, RandomTestUtil.randomString(),
			Collections.singletonMap("offline", true));
		_expectWorkflowTemplate(404, "offline-activation-workflow-template");

		_assertOfflineActivationSubmission(
			null, OfflineActivationSubmissionStatus.WORKFLOW_TEMPLATE_MISSING,
			null,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(_createOfflineActivationBundle())));

		Assert.assertEquals(Collections.emptyList(), _getFileNames());
		Assert.assertEquals(2, _kubernetesMockServer.getRequestCount());
	}

	@Rule
	public TemporaryFolder temporaryFolder = new TemporaryFolder();

	private void _assertLockReleased() {
		ArgumentCaptor<String> argumentCaptor = ArgumentCaptor.forClass(
			String.class);

		Mockito.verify(
			_lockManager
		).lock(
			Mockito.eq(OfflineActivationSubmitter.class.getName()),
			Mockito.eq(_NAMESPACE), Mockito.isNull(), argumentCaptor.capture()
		);

		Mockito.verify(
			_lockManager
		).unlock(
			OfflineActivationSubmitter.class.getName(), _NAMESPACE,
			argumentCaptor.getValue()
		);
	}

	private void _assertOfflineActivationOutcome(
		String expectedMessage,
		OfflineActivationOutcomeStatus expectedOfflineActivationOutcomeStatus,
		String expectedReason,
		OfflineActivationOutcome offlineActivationOutcome) {

		Assert.assertEquals(
			expectedMessage, offlineActivationOutcome.getMessage());
		Assert.assertEquals(
			expectedOfflineActivationOutcomeStatus,
			offlineActivationOutcome.getOfflineActivationOutcomeStatus());
		Assert.assertEquals(
			expectedReason, offlineActivationOutcome.getReason());
	}

	private void _assertOfflineActivationSubmission(
		String expectedMessage,
		OfflineActivationSubmissionStatus
			expectedOfflineActivationSubmissionStatus,
		String expectedWorkflowName,
		OfflineActivationSubmission offlineActivationSubmission) {

		Assert.assertEquals(
			expectedMessage, offlineActivationSubmission.getMessage());
		Assert.assertEquals(
			expectedOfflineActivationSubmissionStatus,
			offlineActivationSubmission.getOfflineActivationSubmissionStatus());
		Assert.assertEquals(
			expectedWorkflowName,
			offlineActivationSubmission.getWorkflowName());
	}

	private String _assertWorkflowCreateRequest(
			String liferayEnvironmentName, String workflowTemplateName)
		throws Exception {

		RecordedRequest recordedRequest =
			_kubernetesMockServer.getLastRequest();

		Assert.assertEquals("POST", recordedRequest.getMethod());

		Buffer buffer = recordedRequest.getBody();

		GenericKubernetesResource genericKubernetesResource =
			Serialization.unmarshal(
				buffer.readUtf8(), GenericKubernetesResource.class);

		Assert.assertEquals(
			"argoproj.io/v1alpha1", genericKubernetesResource.getApiVersion());
		Assert.assertEquals("Workflow", genericKubernetesResource.getKind());

		ObjectMeta objectMeta = genericKubernetesResource.getMetadata();

		Assert.assertEquals(
			workflowTemplateName + "-", objectMeta.getGenerateName());
		Assert.assertNull(objectMeta.getName());

		Map<String, Object> additionalProperties =
			genericKubernetesResource.getAdditionalProperties();

		Map<?, ?> spec = (Map<?, ?>)additionalProperties.get("spec");

		Map<?, ?> arguments = (Map<?, ?>)spec.get("arguments");

		List<?> parameters = (List<?>)arguments.get("parameters");

		Map<?, ?> parameter = (Map<?, ?>)parameters.get(1);

		String offlineActivationBundleFileName = String.valueOf(
			parameter.get("value"));

		Assert.assertTrue(
			offlineActivationBundleFileName.matches(
				"offline-activation-bundle-[0-9a-f-]{36}\\.zip"));

		Assert.assertEquals(
			HashMapBuilder.<String, Object>put(
				"arguments",
				Collections.singletonMap(
					"parameters",
					Arrays.asList(
						_toParameterMap(
							"liferay-environment-name", liferayEnvironmentName),
						_toParameterMap(
							"offline-activation-bundle",
							offlineActivationBundleFileName)))
			).put(
				"workflowTemplateRef",
				Collections.singletonMap("name", workflowTemplateName)
			).build(),
			spec);

		return offlineActivationBundleFileName;
	}

	private String _createLicenseXML(
		String expirationDate, String licenseType, String owner) {

		return _toBase64(
			StringBundler.concat(
				"<licenses><license><license-type>enterprise</license-type>",
				"<owner>", RandomTestUtil.randomString(), "</owner></license>",
				"<license><expiration-date>", expirationDate,
				"</expiration-date><license-type>", licenseType,
				"</license-type><owner>", owner,
				"</owner></license></licenses>"));
	}

	private LiferayEnvironment _createLiferayEnvironment(
		Date activatedDate, String lastActivationWorkflowName,
		LiferayEnvironmentCondition... liferayEnvironmentConditions) {

		return new LiferayEnvironment(
			activatedDate, 2, null, null, null, lastActivationWorkflowName,
			null, Arrays.asList(liferayEnvironmentConditions), null,
			RandomTestUtil.randomString(), _NAMESPACE, true, null, null, null,
			null);
	}

	private Lock _createLock(String owner) {
		Lock lock = Mockito.mock(Lock.class);

		Mockito.when(
			lock.getCreateDate()
		).thenReturn(
			new Date()
		);

		Mockito.when(
			lock.getOwner()
		).thenReturn(
			owner
		);

		return lock;
	}

	private Map<String, Object> _createNode(
		String message, String phase, String type) {

		return HashMapBuilder.<String, Object>put(
			"message", message
		).put(
			"phase", phase
		).put(
			"type", type
		).build();
	}

	private byte[] _createOfflineActivationBundle(String... productIds)
		throws Exception {

		List<Map<String, Object>> addOnMaps = new ArrayList<>();
		Map<String, byte[]> zipEntries = new LinkedHashMap<>();

		for (String productId : productIds) {
			byte[] bytes = RandomTestUtil.randomBytes();

			addOnMaps.add(
				HashMapBuilder.<String, Object>put(
					"productId", productId
				).put(
					"productName", RandomTestUtil.randomString()
				).put(
					"sha256Checksum", _getSHA256Checksum(bytes)
				).build());

			zipEntries.put("add-ons/" + productId + ".lpkg", bytes);
		}

		zipEntries.put(
			"manifest.json",
			_toJSONBytes(
				HashMapBuilder.<String, Object>put(
					"add-ons", addOnMaps
				).put(
					"licenseXML",
					_createLicenseXML(
						_EXPIRATION_DATE, "virtual-cluster", _ENVIRONMENT_ID)
				).put(
					"maxClusterNodes", RandomTestUtil.randomInt()
				).build()));

		return _createZip(zipEntries);
	}

	private OfflineActivationSubmitterImpl
		_createOfflineActivationSubmitterImpl(
			String offlineActivationDirectoryName) {

		OfflineActivationSubmitterImpl offlineActivationSubmitterImpl =
			new OfflineActivationSubmitterImpl(
				_kubernetesClientProvider, offlineActivationDirectoryName);

		ReflectionTestUtil.setFieldValue(
			offlineActivationSubmitterImpl, "_kubernetesEnvironmentDetector",
			(KubernetesEnvironmentDetector)() -> new KubernetesEnvironment(
				null, _kubernetesEnvironmentReason));
		ReflectionTestUtil.setFieldValue(
			offlineActivationSubmitterImpl, "_liferayEnvironmentProvider",
			(LiferayEnvironmentProvider)() -> _liferayEnvironment);
		ReflectionTestUtil.setFieldValue(
			offlineActivationSubmitterImpl, "_lockManager", _lockManager);

		return offlineActivationSubmitterImpl;
	}

	private GenericKubernetesResource _createWorkflow(
		String name, Map<String, Object> status, String workflowTemplateName) {

		GenericKubernetesResource genericKubernetesResource =
			new GenericKubernetesResource();

		genericKubernetesResource.setAdditionalProperty(
			"spec",
			Collections.singletonMap(
				"workflowTemplateRef",
				Collections.singletonMap("name", workflowTemplateName)));

		if (status != null) {
			genericKubernetesResource.setAdditionalProperty("status", status);
		}

		genericKubernetesResource.setApiVersion("argoproj.io/v1alpha1");
		genericKubernetesResource.setKind("Workflow");

		ObjectMeta objectMeta = new ObjectMeta();

		objectMeta.setName(name);
		objectMeta.setNamespace(_NAMESPACE);

		genericKubernetesResource.setMetadata(objectMeta);

		return genericKubernetesResource;
	}

	private byte[] _createZip(Map<String, byte[]> zipEntries) throws Exception {
		ByteArrayOutputStream byteArrayOutputStream =
			new ByteArrayOutputStream();

		try (ZipOutputStream zipOutputStream = new ZipOutputStream(
				byteArrayOutputStream)) {

			for (Map.Entry<String, byte[]> entry : zipEntries.entrySet()) {
				zipOutputStream.putNextEntry(new ZipEntry(entry.getKey()));

				zipOutputStream.write(entry.getValue());

				zipOutputStream.closeEntry();
			}
		}

		return byteArrayOutputStream.toByteArray();
	}

	private void _expectLiferayEnvironmentList(int code, String json) {
		_kubernetesMockServer.expect(
		).get(
		).withPath(
			"/apis/licensing.liferay.com/v1alpha1/namespaces/" + _NAMESPACE +
				"/liferayenvironments"
		).andReturn(
			code, json
		).once();
	}

	private void _expectLiferayEnvironmentList(
		Map<String, String> annotations, int contractVersion,
		String lastActivationWorkflowName, String name,
		Map<String, Object> spec) {

		_expectLiferayEnvironmentList(
			annotations, name, spec,
			HashMapBuilder.<String, Object>put(
				"contractVersion", contractVersion
			).put(
				"environmentId", _ENVIRONMENT_ID
			).put(
				"lastActivationWorkflowName", lastActivationWorkflowName
			).build());
	}

	private void _expectLiferayEnvironmentList(
		Map<String, String> annotations, String name, Map<String, Object> spec,
		Map<String, Object> status) {

		GenericKubernetesResourceList genericKubernetesResourceList =
			new GenericKubernetesResourceList();

		GenericKubernetesResource genericKubernetesResource =
			new GenericKubernetesResource();

		if (spec != null) {
			genericKubernetesResource.setAdditionalProperty("spec", spec);
		}

		genericKubernetesResource.setAdditionalProperty("status", status);
		genericKubernetesResource.setApiVersion(
			"licensing.liferay.com/v1alpha1");
		genericKubernetesResource.setKind("LiferayEnvironment");

		ObjectMeta objectMeta = new ObjectMeta();

		objectMeta.setAnnotations(annotations);
		objectMeta.setName(name);
		objectMeta.setNamespace(_NAMESPACE);

		genericKubernetesResource.setMetadata(objectMeta);

		genericKubernetesResourceList.setItems(
			Collections.singletonList(genericKubernetesResource));

		_expectLiferayEnvironmentList(
			200, Serialization.asJson(genericKubernetesResourceList));
	}

	private void _expectWorkflow(int code, String json, String name) {
		_kubernetesMockServer.expect(
		).get(
		).withPath(
			_WORKFLOWS_PATH + "/" + name
		).andReturn(
			code, json
		).once();
	}

	private void _expectWorkflowCreate(int code, String json) {
		_kubernetesMockServer.expect(
		).post(
		).withPath(
			_WORKFLOWS_PATH
		).andReturn(
			code, json
		).once();
	}

	private void _expectWorkflowList(
		GenericKubernetesResource... genericKubernetesResources) {

		GenericKubernetesResourceList genericKubernetesResourceList =
			new GenericKubernetesResourceList();

		genericKubernetesResourceList.setItems(
			Arrays.asList(genericKubernetesResources));

		_kubernetesMockServer.expect(
		).get(
		).withPath(
			_WORKFLOWS_PATH +
				"?labelSelector=workflows.argoproj.io%2Fcompleted%21%3Dtrue"
		).andReturn(
			200, Serialization.asJson(genericKubernetesResourceList)
		).once();
	}

	private void _expectWorkflowTemplate(int code, String name) {
		String json = _toStatusJSON(code);

		if (code == 200) {
			GenericKubernetesResource genericKubernetesResource =
				new GenericKubernetesResource();

			genericKubernetesResource.setApiVersion("argoproj.io/v1alpha1");
			genericKubernetesResource.setKind("WorkflowTemplate");

			ObjectMeta objectMeta = new ObjectMeta();

			objectMeta.setName(name);
			objectMeta.setNamespace(_NAMESPACE);

			genericKubernetesResource.setMetadata(objectMeta);

			json = Serialization.asJson(genericKubernetesResource);
		}

		_kubernetesMockServer.expect(
		).get(
		).withPath(
			StringBundler.concat(
				"/apis/argoproj.io/v1alpha1/namespaces/", _NAMESPACE,
				"/workflowtemplates/", name)
		).andReturn(
			code, json
		).once();
	}

	private List<String> _getFileNames() throws Exception {
		List<String> fileNames = new ArrayList<>();

		try (DirectoryStream<Path> directoryStream = Files.newDirectoryStream(
				_offlineActivationDirectoryPath)) {

			for (Path path : directoryStream) {
				fileNames.add(String.valueOf(path.getFileName()));
			}
		}

		return ListUtil.sort(fileNames);
	}

	private String _getOfflineActivationBundleFileName() {
		return "offline-activation-bundle-" + RandomTestUtil.randomString() +
			".zip";
	}

	private String _getSHA256Checksum(byte[] bytes) throws Exception {
		MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");

		return StringUtil.bytesToHexString(messageDigest.digest(bytes));
	}

	private void _testGetOfflineActivationOutcomeWhenActivationIsRejected(
		String reason) {

		String message = RandomTestUtil.randomString();
		String workflowName = RandomTestUtil.randomString();

		_liferayEnvironment = _createLiferayEnvironment(
			new Date(), workflowName,
			new LiferayEnvironmentCondition(
				new Date(), message, reason, RandomTestUtil.randomString(),
				"Activated"));

		_assertOfflineActivationOutcome(
			message, OfflineActivationOutcomeStatus.REJECTED, reason,
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));
	}

	private void _testGetOfflineActivationOutcomeWhenWorkflowFails(
		String expectedMessage, Map<String, Object> nodes,
		String workflowMessage) {

		String workflowName = RandomTestUtil.randomString();

		_expectWorkflow(
			200,
			Serialization.asJson(
				_createWorkflow(
					workflowName,
					HashMapBuilder.<String, Object>put(
						"message", workflowMessage
					).put(
						"nodes", nodes
					).put(
						"phase", "Failed"
					).build(),
					RandomTestUtil.randomString())),
			workflowName);

		_assertOfflineActivationOutcome(
			expectedMessage, OfflineActivationOutcomeStatus.FAILED, "Failed",
			_offlineActivationSubmitterImpl.getOfflineActivationOutcome(
				workflowName));
	}

	private void _testSubmitWhenLicenseIsInvalid(
			String expectedMessage, String licenseXML, Integer maxClusterNodes)
		throws Exception {

		_expectLiferayEnvironmentList(
			Collections.emptyMap(), 2, null, RandomTestUtil.randomString(),
			Collections.singletonMap("offline", true));

		_testSubmitWhenOfflineActivationBundleIsInvalid(
			expectedMessage,
			_createZip(
				Collections.singletonMap(
					"manifest.json",
					_toJSONBytes(
						HashMapBuilder.<String, Object>put(
							"licenseXML", licenseXML
						).put(
							"maxClusterNodes", maxClusterNodes
						).build()))));

		Assert.assertEquals(Collections.emptyList(), _getFileNames());
	}

	private void _testSubmitWhenOfflineActivationBundleIsInvalid(
		String expectedMessage, byte[] offlineActivationBundleBytes) {

		_assertOfflineActivationSubmission(
			expectedMessage,
			OfflineActivationSubmissionStatus.INVALID_OFFLINE_ACTIVATION_BUNDLE,
			null,
			_offlineActivationSubmitterImpl.submit(
				new ByteArrayInputStream(offlineActivationBundleBytes)));
	}

	private String _toBase64(String string) {
		Base64.Encoder encoder = Base64.getEncoder();

		return encoder.encodeToString(string.getBytes(StandardCharsets.UTF_8));
	}

	private byte[] _toJSONBytes(Map<String, Object> map) {
		String json = Serialization.asJson(map);

		return json.getBytes(StandardCharsets.UTF_8);
	}

	private byte[] _toManifestJSONBytes(Map<String, Object> addOnMap) {
		return _toJSONBytes(
			HashMapBuilder.<String, Object>put(
				"add-ons", Collections.singletonList(addOnMap)
			).put(
				"licenseXML", _LICENSE_XML
			).build());
	}

	private Map<String, Object> _toParameterMap(String name, String value) {
		return HashMapBuilder.<String, Object>put(
			"name", name
		).put(
			"value", value
		).build();
	}

	private String _toStatusJSON(int code) {
		return Serialization.asJson(
			new StatusBuilder(
			).withCode(
				code
			).withStatus(
				"Failure"
			).build());
	}

	private byte[] _truncateZipEntry(byte[] bytes) {
		ByteBuffer byteBuffer = ByteBuffer.wrap(bytes);

		byteBuffer.order(ByteOrder.LITTLE_ENDIAN);

		int centralDirectoryOffset = byteBuffer.getInt(bytes.length - 6);

		byteBuffer.putInt(centralDirectoryOffset + 20, 5);

		return bytes;
	}

	private static final String _ENVIRONMENT_ID = RandomTestUtil.randomString();

	private static final String _EXPIRATION_DATE =
		"Friday, January 1, 2100 12:00:00 AM GMT";

	private static final String _LICENSE_XML = "PGxpY2Vuc2UvPg==";

	private static final String _NAMESPACE = StringUtil.toLowerCase(
		RandomTestUtil.randomString());

	private static final String _WORKFLOWS_PATH =
		"/apis/argoproj.io/v1alpha1/namespaces/" + _NAMESPACE + "/workflows";

	private KubernetesClientProvider _kubernetesClientProvider;
	private KubernetesEnvironmentReason _kubernetesEnvironmentReason =
		KubernetesEnvironmentReason.OPERATOR_VALID;
	private KubernetesMockServer _kubernetesMockServer;
	private LiferayEnvironment _liferayEnvironment;
	private final LockManager _lockManager = Mockito.mock(LockManager.class);
	private Path _offlineActivationDirectoryPath;
	private OfflineActivationSubmitterImpl _offlineActivationSubmitterImpl;

}