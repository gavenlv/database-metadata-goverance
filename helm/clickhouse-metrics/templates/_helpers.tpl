{{/*
Common name helpers.
*/}}
{{- define "clickhouse-metrics.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{- define "clickhouse-metrics.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{- define "clickhouse-metrics.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" }}
app.kubernetes.io/name: {{ include "clickhouse-metrics.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: clickhouse-metrics
environment: {{ .Values.environment | quote }}
{{- end }}

{{- define "clickhouse-metrics.selectorLabels" -}}
app.kubernetes.io/name: {{ include "clickhouse-metrics.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{- define "clickhouse-metrics.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "clickhouse-metrics.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{- define "clickhouse-metrics.credentialsSecretName" -}}
{{- default (printf "%s-credentials" (include "clickhouse-metrics.fullname" .)) .Values.secretManager.targetSecretName }}
{{- end }}

{{- define "clickhouse-metrics.secretStoreName" -}}
{{- if .Values.secretManager.createSecretStore }}
{{- printf "%s-gcp" (include "clickhouse-metrics.fullname" .) }}
{{- else }}
{{- required "secretManager.secretStoreRef.name is required when createSecretStore is false" .Values.secretManager.secretStoreRef.name }}
{{- end }}
{{- end }}
