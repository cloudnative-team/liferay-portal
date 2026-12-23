/**
 * SPDX-FileCopyrightText: (c) 2026 Liferay, Inc. https://liferay.com
 * SPDX-License-Identifier: LGPL-2.1-or-later OR LicenseRef-Liferay-DXP-EULA-2.0.0-2023-06
 */

package com.liferay.portal.k8s.agent.environment;

/**
 * @author Brian Greenwald
 */
public class OfflineActivationSubmission {

	public OfflineActivationSubmission(
		String message,
		OfflineActivationSubmissionStatus offlineActivationSubmissionStatus,
		String workflowName) {

		_message = message;
		_offlineActivationSubmissionStatus = offlineActivationSubmissionStatus;
		_workflowName = workflowName;
	}

	public String getMessage() {
		return _message;
	}

	public OfflineActivationSubmissionStatus
		getOfflineActivationSubmissionStatus() {

		return _offlineActivationSubmissionStatus;
	}

	public String getWorkflowName() {
		return _workflowName;
	}

	private final String _message;
	private final OfflineActivationSubmissionStatus
		_offlineActivationSubmissionStatus;
	private final String _workflowName;

}