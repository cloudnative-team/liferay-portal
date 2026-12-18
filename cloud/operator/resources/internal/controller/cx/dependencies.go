package cx

import (
	"context"
	"fmt"
	"slices"
	"strings"
	"time"

	cxv1alpha1 "github.com/liferay/liferay-portal/cloud/operator/api/cx/v1alpha1"
	appsv1 "k8s.io/api/apps/v1"
	batchv1 "k8s.io/api/batch/v1"
	corev1 "k8s.io/api/core/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	meta "k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	labels "k8s.io/apimachinery/pkg/labels"
	types "k8s.io/apimachinery/pkg/types"
	controllerruntime "sigs.k8s.io/controller-runtime"
	client "sigs.k8s.io/controller-runtime/pkg/client"
	reconcile "sigs.k8s.io/controller-runtime/pkg/reconcile"
)

const (
	ReasonDependenciesReady    = "DependenciesReady"
	ReasonDependencyCycle      = "DependencyCycle"
	ReasonDependencyNotFound   = "DependencyNotFound"
	ReasonWaitingForDependency = "WaitingForDependency"
)

const dependencyNotFoundGracePeriod = 10 * time.Minute

const dependencyRequeueInterval = 30 * time.Second

// Returns the client extensions that deliver to the DXP namespace, by name. A
// client extension depends on others by name, whether they run in DXP's
// namespace or in a separate one.

func (clientExtensionReconciler *ClientExtensionReconciler) clientExtensionsByName(
	context context.Context,
	dxpNamespace string,
) (map[string][]*cxv1alpha1.ClientExtension, error) {
	var clientExtensionList cxv1alpha1.ClientExtensionList

	if error := clientExtensionReconciler.List(context, &clientExtensionList); error != nil {
		return nil, error
	}

	clientExtensionsByName := map[string][]*cxv1alpha1.ClientExtension{}

	for index := range clientExtensionList.Items {
		clientExtension := &clientExtensionList.Items[index]

		if effectiveDxpNamespace(clientExtension) != dxpNamespace {
			continue
		}

		clientExtensionsByName[clientExtension.Name] = append(
			clientExtensionsByName[clientExtension.Name], clientExtension,
		)
	}

	return clientExtensionsByName, nil
}

func (clientExtensionReconciler *ClientExtensionReconciler) dependenciesCondition(
	clientExtension *cxv1alpha1.ClientExtension,
	context context.Context,
	dxpNamespace string,
) (*metav1.Condition, error) {
	if len(clientExtension.Spec.DependsOn) == 0 {
		return nil, nil
	}

	clientExtensionsByName, error := clientExtensionReconciler.clientExtensionsByName(context, dxpNamespace)

	if error != nil {
		return nil, error
	}

	if cycle := dependencyCycleNames(clientExtensionsByName, clientExtension); cycle != nil {
		condition := newCondition(
			metav1.ConditionFalse,
			fmt.Sprintf("The client extensions depend on each other: %s.", strings.Join(cycle, " -> ")),
			ReasonDependencyCycle,
		)

		return &condition, nil
	}

	reason := ReasonWaitingForDependency
	var waitingFor []string

	for _, dependencyName := range clientExtension.Spec.DependsOn {
		dependencies := clientExtensionsByName[dependencyName]

		if len(dependencies) == 0 {
			reason = ReasonDependencyNotFound

			waitingFor = append(
				waitingFor,
				fmt.Sprintf("%q (no client extension of that name delivers to namespace %q)", dependencyName, dxpNamespace),
			)

			continue
		}

		if len(dependencies) > 1 {
			reason = ReasonDependencyNotFound

			waitingFor = append(
				waitingFor,
				fmt.Sprintf("%q (%d client extensions of that name deliver to namespace %q)", dependencyName, len(dependencies), dxpNamespace),
			)

			continue
		}

		dependency := dependencies[0]

		ready := meta.FindStatusCondition(dependency.Status.Conditions, cxv1alpha1.ConditionReady)

		if ready == nil {
			waitingFor = append(waitingFor, fmt.Sprintf("%q (it has not been reconciled yet)", dependencyName))
		} else if (ready.Status != metav1.ConditionTrue) || (ready.ObservedGeneration != dependency.Generation) {
			waitingFor = append(waitingFor, fmt.Sprintf("%q (%s)", dependencyName, ready.Reason))
		}
	}

	if len(waitingFor) > 0 {
		condition := newCondition(
			metav1.ConditionFalse,
			fmt.Sprintf("Waiting for the client extensions %s to be Ready.", strings.Join(waitingFor, ", ")),
			reason,
		)

		return &condition, nil
	}

	condition := newCondition(
		metav1.ConditionTrue,
		fmt.Sprintf("The client extensions %s are Ready.", strings.Join(clientExtension.Spec.DependsOn, ", ")),
		ReasonDependenciesReady,
	)

	return &condition, nil
}

func dependencyCycleNames(
	clientExtensionsByName map[string][]*cxv1alpha1.ClientExtension,
	start *cxv1alpha1.ClientExtension,
) []string {
	path := []string{start.Name}
	visited := map[string]bool{}

	var visit func(clientExtension *cxv1alpha1.ClientExtension) []string

	visit = func(clientExtension *cxv1alpha1.ClientExtension) []string {
		for _, dependencyName := range clientExtension.Spec.DependsOn {
			if dependencyName == start.Name {
				return append(slices.Clone(path), dependencyName)
			}

			if visited[dependencyName] || (len(clientExtensionsByName[dependencyName]) != 1) {
				continue
			}

			visited[dependencyName] = true

			path = append(path, dependencyName)

			if cycle := visit(clientExtensionsByName[dependencyName][0]); cycle != nil {
				return cycle
			}

			path = path[:len(path)-1]
		}

		return nil
	}

	return visit(start)
}

// A missing dependency counts as Pending for this long, because Argo CD may not
// have applied it yet. Afterwards the client extension is Degraded.

func dependencyNotFoundGraceRemaining(status *cxv1alpha1.ClientExtensionStatus) time.Duration {
	dependenciesReady := meta.FindStatusCondition(status.Conditions, cxv1alpha1.ConditionDependenciesReady)

	if (dependenciesReady == nil) || (dependenciesReady.Reason != ReasonDependencyNotFound) {
		return 0
	}

	return max(time.Until(dependenciesReady.LastTransitionTime.Add(dependencyNotFoundGracePeriod)), 0)
}

func isDependenciesGate(schedulingGate corev1.PodSchedulingGate) bool {
	return schedulingGate.Name == cxv1alpha1.SchedulingGateDependencies
}

// Returns the selector of the workload's own pods: the selector of a Deployment
// or a Job, which Kubernetes ties to the Job's UID, and the pod template's
// labels for a CronJob, which has no selector.

func podSelector(workload client.Object) *metav1.LabelSelector {
	if deployment, ok := workload.(*appsv1.Deployment); ok {
		return deployment.Spec.Selector
	}

	if job, ok := workload.(*batchv1.Job); ok {
		if job.Spec.Selector != nil {
			return job.Spec.Selector
		}

		return metav1.SetAsLabelSelector(labels.Set{batchv1.JobNameLabel: job.Name})
	}

	podTemplate := podTemplateOf(workload)

	if (podTemplate == nil) || (len(podTemplate.Labels) == 0) {
		return nil
	}

	return &metav1.LabelSelector{MatchLabels: podTemplate.Labels}
}

// Removes the dependencies scheduling gate from the pods of the client
// extension's workload, which the chart adds when the client extension depends
// on others, so that the scheduler places them. New pods, such as those of a
// rolling Deployment, carry the gate again and are released by the next
// reconcile.

func (clientExtensionReconciler *ClientExtensionReconciler) releaseGatedPods(
	clientExtension *cxv1alpha1.ClientExtension,
	context context.Context,
) error {
	workloadRef := clientExtension.Spec.WorkloadRef

	if workloadRef == nil {
		return nil
	}

	workload, error := workloadRef.NewObject()

	if error != nil {
		return error
	}

	error = clientExtensionReconciler.APIReader.Get(
		context, types.NamespacedName{Name: workloadRef.Name, Namespace: clientExtension.Namespace}, workload,
	)

	if apierrors.IsNotFound(error) {
		return nil
	}

	if error != nil {
		return error
	}

	pods, error := clientExtensionReconciler.listPods(context, clientExtension.Namespace, podSelector(workload))

	if error != nil {
		return error
	}

	for index := range pods {
		pod := &pods[index]

		if !slices.ContainsFunc(pod.Spec.SchedulingGates, isDependenciesGate) {
			continue
		}

		patch := client.MergeFrom(pod.DeepCopy())

		pod.Spec.SchedulingGates = slices.DeleteFunc(pod.Spec.SchedulingGates, isDependenciesGate)

		if error := clientExtensionReconciler.Patch(context, pod, patch); client.IgnoreNotFound(error) != nil {
			return error
		}

		clientExtensionReconciler.Recorder.Event(
			clientExtension, corev1.EventTypeNormal, "PodReleased",
			fmt.Sprintf(
				"Released pod %q because the client extensions %s are Ready.", pod.Name,
				strings.Join(clientExtension.Spec.DependsOn, ", "),
			),
		)
	}

	return nil
}

// Reconciles the client extensions that depend on one whose status changed.

func (clientExtensionReconciler *ClientExtensionReconciler) requestsForDependents(
	context context.Context,
	object client.Object,
) []reconcile.Request {
	changedClientExtension, ok := object.(*cxv1alpha1.ClientExtension)

	if !ok {
		return nil
	}

	var clientExtensionList cxv1alpha1.ClientExtensionList

	if error := clientExtensionReconciler.List(context, &clientExtensionList); error != nil {
		controllerruntime.LoggerFrom(context).Error(error, "Unable to list client extensions")

		return nil
	}

	dxpNamespace := effectiveDxpNamespace(changedClientExtension)

	var requests []reconcile.Request

	for index := range clientExtensionList.Items {
		clientExtension := &clientExtensionList.Items[index]

		if !slices.Contains(clientExtension.Spec.DependsOn, changedClientExtension.Name) ||
			(effectiveDxpNamespace(clientExtension) != dxpNamespace) {

			continue
		}

		requests = append(requests, reconcile.Request{NamespacedName: client.ObjectKeyFromObject(clientExtension)})
	}

	return requests
}
