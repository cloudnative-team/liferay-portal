package cx

import (
	"context"
	"strings"
	"testing"
	"time"

	cxv1alpha1 "github.com/liferay/liferay-portal/cloud/operator/api/cx/v1alpha1"
	batchv1 "k8s.io/api/batch/v1"
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	types "k8s.io/apimachinery/pkg/types"
)

func TestDependenciesConditionReportsCycle(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-cx")
	baker := newClientExtension("liferay-dev", "baker", "liferay-cx")
	charlie := newClientExtension("liferay-dev", "charlie", "liferay-cx")

	able.Spec.DependsOn = []string{"baker"}
	baker.Spec.DependsOn = []string{"charlie"}
	charlie.Spec.DependsOn = []string{"able"}

	clientExtensionReconciler := newClientExtensionReconciler(nil, t, able, baker, charlie)

	condition, error := clientExtensionReconciler.dependenciesCondition(able, context.Background(), "liferay-dev")

	if error != nil {
		t.Fatal(error)
	}

	if (condition.Reason != ReasonDependencyCycle) || !strings.Contains(condition.Message, "able -> baker -> charlie -> able") {
		t.Errorf("condition = %s: %s, want a cycle able -> baker -> charlie -> able", condition.Reason, condition.Message)
	}
}

func TestDependenciesConditionResolvesByDxpNamespace(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-dev")
	baker := newClientExtension("liferay-dev", "baker", "liferay-dev-cx")
	otherBaker := newClientExtension("liferay-prd", "baker", "liferay-prd")

	able.Spec.DependsOn = []string{"baker", "dog"}

	setReady(baker)

	clientExtensionReconciler := newClientExtensionReconciler(nil, t, able, baker, otherBaker)

	condition, error := clientExtensionReconciler.dependenciesCondition(able, context.Background(), "liferay-dev")

	if error != nil {
		t.Fatal(error)
	}

	if (condition.Reason != ReasonDependencyNotFound) || strings.Contains(condition.Message, `"baker"`) ||
		!strings.Contains(condition.Message, `"dog" (no client extension of that name delivers to namespace "liferay-dev")`) {

		t.Errorf("condition = %s: %s, want to wait for dog only", condition.Reason, condition.Message)
	}
}

func TestDependenciesConditionWaitsForStaleReady(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-cx")
	baker := newClientExtension("liferay-dev", "baker", "liferay-cx")

	able.Spec.DependsOn = []string{"baker"}

	setReady(baker)

	baker.Generation = 2

	clientExtensionReconciler := newClientExtensionReconciler(nil, t, able, baker)

	condition, error := clientExtensionReconciler.dependenciesCondition(able, context.Background(), "liferay-dev")

	if error != nil {
		t.Fatal(error)
	}

	if condition.Status != metav1.ConditionFalse {
		t.Errorf("condition = %s, want False while baker's Ready is for an earlier generation", condition.Status)
	}
}

func TestReconcileDegradesMissingDependencyAfterGracePeriod(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-cx")

	able.Spec.DependsOn = []string{"bacth"}

	clientExtensionReconciler := newClientExtensionReconciler(
		nil, t, able, newDxpMetadataConfigMap("liferay-dev", "liferay.com"), newDxpNamespace(),
		newPolicyConfigMap("liferay-cx"),
	)

	if phase, _ := reconcileClientExtension(able, clientExtensionReconciler, t); phase != cxv1alpha1.PhasePending {
		t.Fatalf("phase = %s, want %s within the grace period", phase, cxv1alpha1.PhasePending)
	}

	updatedClientExtension := getClientExtension(able, clientExtensionReconciler, t)

	for index := range updatedClientExtension.Status.Conditions {
		updatedClientExtension.Status.Conditions[index].LastTransitionTime = metav1.NewTime(
			time.Now().Add(-dependencyNotFoundGracePeriod - time.Minute),
		)
	}

	if error := clientExtensionReconciler.Status().Update(context.Background(), updatedClientExtension); error != nil {
		t.Fatal(error)
	}

	if phase, _ := reconcileClientExtension(able, clientExtensionReconciler, t); phase != cxv1alpha1.PhaseDegraded {
		t.Errorf("phase = %s, want %s after the grace period", phase, cxv1alpha1.PhaseDegraded)
	}
}

func TestReconcileReleasesGatedPodsOnceDependenciesAreReady(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-cx")
	baker := newClientExtension("liferay-dev", "baker", "liferay-cx")

	able.Spec.DependsOn = []string{"baker"}
	able.Spec.WorkloadRef = &cxv1alpha1.WorkloadRef{Kind: cxv1alpha1.WorkloadKindDeployment, Name: "able"}

	podTemplate := newInitializedPodTemplate()

	podTemplate.Labels = map[string]string{"app.kubernetes.io/instance": "able"}

	deployment := newDeployment(podTemplate)

	deployment.Spec.Selector = &metav1.LabelSelector{MatchLabels: podTemplate.Labels}

	clientExtensionReconciler := newClientExtensionReconciler(
		nil, t, able, baker, deployment, newGatedPod(podTemplate.Labels, "able-0"), newDxpMetadataConfigMap("liferay-dev", "liferay.com"),
		newDxpNamespace(), newPolicyConfigMap("liferay-cx"),
	)

	if phase, _ := reconcileClientExtension(able, clientExtensionReconciler, t); phase != cxv1alpha1.PhasePending {
		t.Errorf("phase = %s, want %s while baker is not Ready", phase, cxv1alpha1.PhasePending)
	}

	if condition := getCondition(able, clientExtensionReconciler, cxv1alpha1.ConditionReady, t); condition.Reason != ReasonWaitingForDependency {
		t.Errorf("Ready = %s: %s, want %s", condition.Reason, condition.Message, ReasonWaitingForDependency)
	}

	if gates := getSchedulingGates(clientExtensionReconciler, "able-0", t); len(gates) != 1 {
		t.Fatalf("scheduling gates = %v, want the dependencies gate while baker is not Ready", gates)
	}

	if phase, _ := reconcileClientExtension(baker, clientExtensionReconciler, t); phase != cxv1alpha1.PhaseReady {
		t.Fatalf("baker phase = %s, want %s", phase, cxv1alpha1.PhaseReady)
	}

	if requests := clientExtensionReconciler.requestsForDependents(
		context.Background(), getClientExtension(baker, clientExtensionReconciler, t),
	); (len(requests) != 1) || (requests[0].Name != "able") {
		t.Errorf("requestsForDependents(baker) = %v, want able", requests)
	}

	if phase, _ := reconcileClientExtension(able, clientExtensionReconciler, t); phase != cxv1alpha1.PhaseReady {
		t.Errorf("phase = %s, want %s once baker is Ready", phase, cxv1alpha1.PhaseReady)
	}

	if condition := getCondition(able, clientExtensionReconciler, cxv1alpha1.ConditionDependenciesReady, t); condition.Status != metav1.ConditionTrue {
		t.Errorf("DependenciesReady = %s: %s, want True", condition.Status, condition.Message)
	}

	if gates := getSchedulingGates(clientExtensionReconciler, "able-0", t); len(gates) != 0 {
		t.Errorf("scheduling gates = %v, want none once baker is Ready", gates)
	}
}

func TestReconcileReportsNoDependenciesConditionWithoutDependsOn(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-cx")

	clientExtensionReconciler := newClientExtensionReconciler(
		nil, t, able, newDxpMetadataConfigMap("liferay-dev", "liferay.com"), newDxpNamespace(),
		newPolicyConfigMap("liferay-cx"),
	)

	reconcileClientExtension(able, clientExtensionReconciler, t)

	if condition := getCondition(
		able, clientExtensionReconciler, cxv1alpha1.ConditionDependenciesReady, t,
	); condition != nil {
		t.Errorf("DependenciesReady = %v, want none", condition)
	}
}

func TestReconcileRestartsGracePeriodWhenDependencyGoesMissing(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-cx")
	baker := newClientExtension("liferay-dev", "baker", "liferay-cx")

	able.Spec.DependsOn = []string{"baker"}

	clientExtensionReconciler := newClientExtensionReconciler(
		nil, t, able, baker, newDxpMetadataConfigMap("liferay-dev", "liferay.com"), newDxpNamespace(),
		newPolicyConfigMap("liferay-cx"),
	)

	reconcileClientExtension(able, clientExtensionReconciler, t)

	updatedClientExtension := getClientExtension(able, clientExtensionReconciler, t)

	for index := range updatedClientExtension.Status.Conditions {
		updatedClientExtension.Status.Conditions[index].LastTransitionTime = metav1.NewTime(
			time.Now().Add(-dependencyNotFoundGracePeriod - time.Minute),
		)
	}

	if error := clientExtensionReconciler.Status().Update(context.Background(), updatedClientExtension); error != nil {
		t.Fatal(error)
	}

	if error := clientExtensionReconciler.Delete(context.Background(), baker); error != nil {
		t.Fatal(error)
	}

	if phase, _ := reconcileClientExtension(able, clientExtensionReconciler, t); phase != cxv1alpha1.PhasePending {
		t.Errorf("phase = %s, want %s: the grace period starts when baker goes missing", phase, cxv1alpha1.PhasePending)
	}

	if condition := getCondition(able, clientExtensionReconciler, cxv1alpha1.ConditionDependenciesReady, t); condition.Reason != ReasonDependencyNotFound {
		t.Errorf("DependenciesReady = %s: %s, want %s", condition.Reason, condition.Message, ReasonDependencyNotFound)
	}
}

func TestReleaseGatedPodsReleasesOnlyTheJobsOwnPods(t *testing.T) {
	able := newClientExtension("liferay-dev", "able", "liferay-cx")

	able.Spec.WorkloadRef = &cxv1alpha1.WorkloadRef{Kind: cxv1alpha1.WorkloadKindJob, Name: "able"}

	ableLabels := map[string]string{"app.kubernetes.io/instance": "able", batchv1.ControllerUidLabel: "able-uid"}

	job := &batchv1.Job{
		ObjectMeta: metav1.ObjectMeta{Name: "able", Namespace: "liferay-cx"},
		Spec: batchv1.JobSpec{
			Selector: &metav1.LabelSelector{MatchLabels: map[string]string{batchv1.ControllerUidLabel: "able-uid"}},
			Template: corev1.PodTemplateSpec{ObjectMeta: metav1.ObjectMeta{Labels: ableLabels}},
		},
	}

	clientExtensionReconciler := newClientExtensionReconciler(
		nil, t, able, job, newGatedPod(ableLabels, "able-0"),
		newGatedPod(map[string]string{"app.kubernetes.io/instance": "able", batchv1.ControllerUidLabel: "baker-uid"}, "baker-0"),
	)

	if error := clientExtensionReconciler.releaseGatedPods(able, context.Background()); error != nil {
		t.Fatal(error)
	}

	if gates := getSchedulingGates(clientExtensionReconciler, "able-0", t); len(gates) != 0 {
		t.Errorf("able-0 scheduling gates = %v, want none", gates)
	}

	if gates := getSchedulingGates(clientExtensionReconciler, "baker-0", t); len(gates) != 1 {
		t.Errorf("baker-0 scheduling gates = %v, want the dependencies gate: baker-0 belongs to another Job", gates)
	}
}

func getSchedulingGates(
	clientExtensionReconciler *ClientExtensionReconciler,
	podName string,
	t *testing.T,
) []corev1.PodSchedulingGate {
	t.Helper()

	var pod corev1.Pod

	if error := clientExtensionReconciler.Get(
		context.Background(), types.NamespacedName{Name: podName, Namespace: "liferay-cx"}, &pod,
	); error != nil {
		t.Fatal(error)
	}

	return pod.Spec.SchedulingGates
}

func newGatedPod(labels map[string]string, name string) *corev1.Pod {
	return &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{Labels: labels, Name: name, Namespace: "liferay-cx"},
		Spec: corev1.PodSpec{
			Containers:      []corev1.Container{{Image: "liferay/batch", Name: name}},
			SchedulingGates: []corev1.PodSchedulingGate{{Name: cxv1alpha1.SchedulingGateDependencies}},
		},
	}
}

func setReady(clientExtension *cxv1alpha1.ClientExtension) {
	clientExtension.Generation = 1
	clientExtension.Status.Conditions = []metav1.Condition{{
		ObservedGeneration: 1,
		Reason:             ReasonReady,
		Status:             metav1.ConditionTrue,
		Type:               cxv1alpha1.ConditionReady,
	}}
}
