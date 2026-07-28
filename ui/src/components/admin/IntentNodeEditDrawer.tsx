import { Button, Drawer, Form, Input, InputNumber, Select, Switch, Tag, Typography } from "antd";
import { useEffect, useMemo } from "react";
import IntentKnowledgeBaseBindPanel from "./IntentKnowledgeBaseBindPanel.tsx";
import type {
  CreateIntentNodeRequest,
  IntentKind,
  IntentNodeLevel,
  IntentNodeVO,
  KnowledgeBaseVO,
  ScopePolicy,
  ToolVO,
  UpdateIntentNodeRequest,
} from "../../types/admin.ts";

export type IntentNodeEditSubmitValue =
  | {
      mode: "create";
      payload: CreateIntentNodeRequest;
      knowledgeBaseIds: string[];
    }
  | {
      mode: "edit";
      payload: UpdateIntentNodeRequest;
      knowledgeBaseIds: string[];
    };

interface IntentNodeEditDrawerProps {
  open: boolean;
  mode: "create" | "edit";
  node?: IntentNodeVO | null;
  parentNode?: IntentNodeVO | null;
  knowledgeBases: KnowledgeBaseVO[];
  optionalTools: ToolVO[];
  onClose: () => void;
  onSubmit: (value: IntentNodeEditSubmitValue) => Promise<void> | void;
  submitting?: boolean;
}

interface IntentNodeFormValues {
  name: string;
  description?: string;
  aliasesText?: string;
  examplesText?: string;
  negativeExamplesText?: string;
  intentKind?: IntentKind;
  scopePolicy?: ScopePolicy;
  allowedTools: string[];
  systemPromptOverride?: string;
  enabled: boolean;
  sortOrder?: number;
  knowledgeBaseIds: string[];
}

function deriveCreateLevel(parentNode?: IntentNodeVO | null): IntentNodeLevel {
  if (!parentNode) {
    return "DOMAIN";
  }
  if (parentNode.nodeLevel === "DOMAIN") {
    return "CATEGORY";
  }
  return "TOPIC";
}

function sanitizeString(value?: string): string | undefined {
  const trimmed = value?.trim();
  return trimmed ? trimmed : undefined;
}

function sanitizeNullableString(value?: string): string | null {
  const trimmed = value?.trim();
  return trimmed ? trimmed : null;
}

function sanitizeList(values?: string[]): string[] {
  return (values ?? [])
    .map((value) => value.trim())
    .filter(Boolean);
}

function sanitizeExamplesText(value?: string): string[] {
  return (value ?? "")
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean);
}

export default function IntentNodeEditDrawer({
  open,
  mode,
  node,
  parentNode,
  knowledgeBases,
  optionalTools,
  onClose,
  onSubmit,
  submitting = false,
}: IntentNodeEditDrawerProps) {
  const [form] = Form.useForm<IntentNodeFormValues>();
  const currentLevel: IntentNodeLevel =
    mode === "create"
      ? deriveCreateLevel(parentNode)
      : node?.nodeLevel ?? "TOPIC";
  const watchedIntentKind = Form.useWatch("intentKind", form);
  const isTopicNode = currentLevel === "TOPIC";
  const showKnowledgeBaseBindings = isTopicNode && watchedIntentKind === "KB";
  const showToolBindings = isTopicNode && watchedIntentKind === "TOOL";
  const showSystemPrompt = isTopicNode && watchedIntentKind === "SYSTEM";

  useEffect(() => {
    if (!open) {
      form.resetFields();
      return;
    }
    form.setFieldsValue({
      name: node?.name ?? "",
      description: node?.description ?? "",
      aliasesText: (node?.aliases ?? []).join("\n"),
      examplesText: (node?.examples ?? []).join("\n"),
      negativeExamplesText: (node?.negativeExamples ?? []).join("\n"),
      intentKind: isTopicNode ? node?.intentKind ?? "KB" : undefined,
      scopePolicy: node?.scopePolicy ?? "FALLBACK_ALLOWED",
      allowedTools: node?.allowedTools ?? [],
      systemPromptOverride: node?.systemPromptOverride ?? "",
      enabled: node?.enabled ?? true,
      sortOrder: node?.sortOrder,
      knowledgeBaseIds: node?.knowledgeBaseIds ?? [],
    });
  }, [form, isTopicNode, node, open]);

  const toolOptions = useMemo(
    () =>
      optionalTools.map((tool) => ({
        value: tool.name,
        label: `${tool.name} · ${tool.source === "MCP" ? "MCP" : "System"} · ${tool.status} · ${tool.effectClass} · schema ${tool.schemaQuality}${tool.requiresConfirmation ? " · confirmation required" : ""}`,
      })),
    [optionalTools],
  );

  const drawerTitle = mode === "create" ? "Create intent node" : "Edit intent node";

  const handleFinish = async (values: IntentNodeFormValues) => {
    const finalIntentKind = isTopicNode ? values.intentKind : undefined;
    const knowledgeBaseIds =
      finalIntentKind === "KB" ? sanitizeList(values.knowledgeBaseIds) : [];

    if (mode === "create") {
      const payload: CreateIntentNodeRequest = {
        parentId: parentNode?.id,
        nodeLevel: currentLevel,
        name: values.name.trim(),
        description: sanitizeString(values.description),
        aliases: sanitizeExamplesText(values.aliasesText),
        examples: sanitizeExamplesText(values.examplesText),
        negativeExamples: sanitizeExamplesText(values.negativeExamplesText),
        intentKind: finalIntentKind,
        scopePolicy:
          finalIntentKind === "KB"
            ? values.scopePolicy ?? "FALLBACK_ALLOWED"
            : undefined,
        allowedTools:
          finalIntentKind === "TOOL" ? sanitizeList(values.allowedTools) : [],
        systemPromptOverride:
          finalIntentKind === "SYSTEM"
            ? sanitizeString(values.systemPromptOverride)
            : undefined,
        enabled: values.enabled,
        sortOrder: values.sortOrder,
      };

      await onSubmit({
        mode,
        payload,
        knowledgeBaseIds,
      });
      return;
    }

    const payload: UpdateIntentNodeRequest = {
      name: values.name.trim(),
      description: sanitizeNullableString(values.description),
      aliases: sanitizeExamplesText(values.aliasesText),
      examples: sanitizeExamplesText(values.examplesText),
      negativeExamples: sanitizeExamplesText(values.negativeExamplesText),
      intentKind: finalIntentKind,
      scopePolicy:
        finalIntentKind === "KB"
          ? values.scopePolicy ?? "FALLBACK_ALLOWED"
          : undefined,
      allowedTools:
        finalIntentKind === "TOOL" ? sanitizeList(values.allowedTools) : [],
      systemPromptOverride:
        finalIntentKind === "SYSTEM"
          ? sanitizeNullableString(values.systemPromptOverride)
          : null,
      enabled: values.enabled,
      sortOrder: values.sortOrder,
    };

    await onSubmit({
      mode,
      payload,
      knowledgeBaseIds,
    });
  };

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width={560}
      title={drawerTitle}
      destroyOnClose
      className="admin-dark-drawer"
    >
      <div className="space-y-5">
        <div className="rounded-section border border-white/[0.06] bg-white/[0.04] px-5 py-4">
          <div className="flex flex-wrap items-center gap-2">
            <Tag color="geekblue">{currentLevel}</Tag>
            {parentNode ? <Tag color="default">Parent: {parentNode.name}</Tag> : <Tag color="default">Root node</Tag>}
          </div>
          <Typography.Text className="mt-3 block text-sm leading-6 !text-white/60">
            {isTopicNode
              ? "Topic nodes narrow the runtime scope: pin KBs for retrieval, restrict which tools the agent may call, or answer from a system template. Leaving the scope empty inherits the agent's defaults."
              : "Non-leaf nodes are used only for hierarchical routing and classification."}
          </Typography.Text>
        </div>

        <Form<IntentNodeFormValues>
          form={form}
          layout="vertical"
          onFinish={(values) => {
            void handleFinish(values);
          }}
        >
          <Form.Item
            label="Name"
            name="name"
            rules={[{ required: true, message: "Node name is required." }]}
          >
            <Input size="large" className="" placeholder="e.g. Leave Policy" />
          </Form.Item>

          <Form.Item label="Description" name="description">
            <Input.TextArea
              rows={3}
              className=""
              placeholder="Short operator-facing explanation for this node"
            />
          </Form.Item>

          <div className="grid gap-4 md:grid-cols-[1fr_160px]">
            <Form.Item
              label="Aliases"
              name="aliasesText"
              extra="Enter one alternative name per line. An exact alias match routes deterministically."
            >
              <Input.TextArea
                rows={3}
                placeholder={"例如：\n采购单查询\n进货单查询"}
              />
            </Form.Item>
            <Form.Item label="Sort order" name="sortOrder">
              <InputNumber min={0} className="!w-full" />
            </Form.Item>
          </div>

          <Form.Item
            label="Examples"
            name="examplesText"
            extra="Enter one sample user query per line."
          >
            <Input.TextArea
              rows={5}
              placeholder={"例如：\n新加坡现在天气怎么样\n东京空气质量如何"}
            />
          </Form.Item>

          <Form.Item
            label="Negative examples"
            name="negativeExamplesText"
            extra="Enter one query per line that must NOT route here."
          >
            <Input.TextArea
              rows={3}
              placeholder={"例如：\n帮我创建采购单"}
            />
          </Form.Item>

          <Form.Item label="Enabled" name="enabled" valuePropName="checked">
            <Switch />
          </Form.Item>

          {isTopicNode ? (
            <>
              <Form.Item
                label="Intent kind"
                name="intentKind"
                rules={[{ required: true, message: "Intent kind is required." }]}
              >
                <Select
                  options={[
                    { value: "KB", label: "KB" },
                    { value: "TOOL", label: "TOOL" },
                    { value: "SYSTEM", label: "SYSTEM" },
                  ]}
                />
              </Form.Item>

              {showKnowledgeBaseBindings ? (
                <>
                  <Form.Item label="Scope policy" name="scopePolicy">
                    <Select
                      options={[
                        { value: "STRICT", label: "STRICT" },
                        {
                          value: "FALLBACK_ALLOWED",
                          label: "FALLBACK_ALLOWED",
                        },
                      ]}
                    />
                  </Form.Item>
                  <Form.Item name="knowledgeBaseIds" className="mb-0">
                    <IntentKnowledgeBaseBindPanel knowledgeBases={knowledgeBases} />
                  </Form.Item>
                </>
              ) : null}

              {showToolBindings ? (
                <Form.Item
                  label="Allowed tools"
                  name="allowedTools"
                  extra="Narrows which optional tools are exposed when this intent fires. Leave empty to inherit the agent's default tool pool."
                >
                  <Select
                    mode="multiple"
                    allowClear
                    placeholder="Pick a subset to narrow, or leave empty to inherit agent defaults"
                    options={toolOptions}
                    optionFilterProp="label"
                  />
                </Form.Item>
              ) : null}

              {showSystemPrompt ? (
                <Form.Item
                  label="System prompt override"
                  name="systemPromptOverride"
                  rules={[
                    {
                      required: true,
                      message: "System intents should provide a response template.",
                    },
                  ]}
                >
                  <Input.TextArea
                    rows={6}
                    className=""
                    placeholder="Template or direct-response prompt used by the orchestrator"
                  />
                </Form.Item>
              ) : null}
            </>
          ) : null}

          <div className="flex items-center justify-end gap-3">
            <Button onClick={onClose} className="">
              Cancel
            </Button>
            <Button
              htmlType="submit"
              type="primary"
              loading={submitting}
              className=""
            >
              {mode === "create" ? "Create node" : "Save changes"}
            </Button>
          </div>
        </Form>
      </div>
    </Drawer>
  );
}
