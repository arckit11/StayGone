{{- define "pod.name" -}}
{{- printf "%s-pod" .Release.Name | trunc 50 | trimSuffix "-" -}}
{{- end -}}

{{- define "pod.labels" -}}
app.kubernetes.io/name: {{ .Chart.Name }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end -}}

{{- define "pod.secret" -}}
{{- default (include "pod.name" .) .Values.database.existingSecret -}}
{{- end -}}
