package io.agentpoc.demo;

import tools.jackson.databind.JsonNode;
import java.util.LinkedHashSet;

/** Static offline review page generated only from the successful receipt and owner-scoped trace. */
final class DemoReport {
    private DemoReport(){}
    private static String esc(String s){
        return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
            .replace("\"","&quot;").replace("'","&#39;");
    }
    private static String v(JsonNode n,String field){return esc(n.path(field).asText("—"));}
    static String render(JsonNode receipt,JsonNode trace){
        var body=new StringBuilder("""
            <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
            <title>Agent PoC · M19 实际执行收据</title>
            <style>
            :root{font-family:system-ui,-apple-system,sans-serif;color:#172b42;background:#eef2f6}
            body{max-width:980px;margin:auto;padding:36px 18px}header,section{background:#fff;border:1px solid #d9e2ec;border-radius:16px;padding:24px;margin-bottom:18px}
            h1{font-size:28px;margin:10px 0}h2{font-size:19px;margin:0 0 15px}p{line-height:1.6}
            .tag{display:inline-block;background:#dff5e7;color:#166534;padding:5px 12px;border-radius:99px;font-weight:700}
            .stats{display:grid;grid-template-columns:repeat(auto-fit,minmax(115px,1fr));gap:10px}
            .stat{background:#f3f7fb;padding:12px;border-radius:10px}.stat strong{display:block;font-size:24px}
            table{width:100%;border-collapse:collapse;text-align:left}th,td{padding:10px 8px;border-bottom:1px solid #e3e9ef;vertical-align:top}
            th{font-size:13px;color:#52667a}.scroll{overflow-x:auto}code{overflow-wrap:anywhere;font-family:ui-monospace,monospace;font-size:13px}
            .flow{display:flex;flex-wrap:wrap;gap:8px;align-items:center}.box{border:1px solid #b7d3e8;background:#f4f9fd;padding:12px;border-radius:10px;min-width:125px}
            .arrow{color:#536d85;font-weight:700}.badge{color:#166534;font-weight:600}dt{font-size:13px;color:#52667a}dd{margin:2px 0 12px;overflow-wrap:anywhere}
            a{color:#15588c}small{color:#52667a}.result{background:#0f253a;color:#dcf4ff;padding:16px;border-radius:10px;overflow-wrap:anywhere}
            </style></head><body><header>
            <span class="tag">已完成 · 显式 ACK</span>
            <h1>Enterprise Agent PoC · M19</h1><p>本页来自实际合成演示的 Task Trace 与交付收据。真实 Harness / HTTP A2A，模型为本地脚本，不调用付费 LLM。</p>
            """);
        body.append("<p><b>入口：</b>").append(v(receipt,"scenario")).append("　<b>真实模型调用：</b> ")
            .append(v(receipt,"providerCalls")).append("</p><div class=\"stats\">");
        for(String[] metric:new String[][]{{"tasks","控制 Task"},{"attempts","执行 Attempt"},{"sessions","独立 Session"},{"workspaces","共享 Workspace"}})
            body.append("<div class=\"stat\"><strong>").append(v(receipt,metric[0])).append("</strong>").append(metric[1]).append("</div>");
        body.append("</div></header><section><h2>实际任务节点与依赖</h2>");
        var sections=trace.path("sections");
        body.append("<div class=\"scroll\"><table><thead><tr><th>节点 / 能力</th><th>实际 Runtime</th><th>状态</th><th>Session</th></tr></thead><tbody>");
        for(JsonNode graphNode:trace.path("graphNodes")){
            String taskId=graphNode.path("control_task_id").asText("");
            var runtimes=new LinkedHashSet<String>();var sessions=new LinkedHashSet<String>();
            for(JsonNode binding:sections.path("workerBindings"))if(taskId.equals(binding.path("control_task_id").asText())){
                runtimes.add(v(binding,"runtime_kind")+" · "+v(binding,"runtime_version"));sessions.add(v(binding,"session_id"));
            }
            String status="未知";
            for(JsonNode task:sections.path("tasks"))if(taskId.equals(task.path("control_task_id").asText()))status=v(task,"status");
            body.append("<tr><td><b>").append(v(graphNode,"node_id")).append("</b><br><small>").append(v(graphNode,"capability_id"))
                .append("</small></td><td>").append(String.join("<br>",runtimes)).append("</td><td class=\"badge\">").append(status)
                .append("</td><td><code>").append(String.join("<br>",sessions)).append("</code></td></tr>");
        }
        body.append("</tbody></table></div><p><b>依赖（实际 Graph Edge）：</b></p><div class=\"flow\">");
        for(JsonNode edge:trace.path("graphEdges"))body.append("<div class=\"box\">").append(v(edge,"source_node_id")).append(" <span class=\"arrow\">→</span> ")
            .append(v(edge,"target_node_id")).append("<br><small>").append(v(edge,"input_name")).append("</small></div>");
        body.append("</div></section><section><h2>Planner 与 Harness 证据</h2>");
        JsonNode planner=receipt.path("planner");
        if(planner.path("executed").asBoolean()){
            body.append("<p>Embabel GOAP 提案已由独立编译器接纳；成本 ").append(v(planner,"totalCost")).append("。Plan ID <code>")
                .append(v(planner,"planId")).append("</code></p>");
        }else body.append("<p>固定 A2A diamond 路径；未隐式调用 Planner。</p>");
        body.append("<div class=\"scroll\"><table><tr><th>Runtime</th><th>能力</th><th>脚本模型轮次</th><th>实际工具调用</th></tr>");
        for(JsonNode h:receipt.path("harnesses"))body.append("<tr><td>").append(v(h,"runtime")).append(" / ").append(v(h,"version"))
            .append("</td><td>").append(v(h,"capability")).append("</td><td>").append(v(h,"scriptedModelCalls"))
            .append("</td><td>").append(v(h,"toolCalls")).append("</td></tr>");
        body.append("</table></div></section><section><h2>A2A 派发、观察与恢复</h2><div class=\"scroll\"><table><tr><th>能力</th><th>远端 Task ID</th><th>Send</th><th>Get</th></tr>");
        for(JsonNode peer:receipt.path("remotePeers"))body.append("<tr><td>").append(v(peer,"capability"))
            .append("</td><td><code>").append(v(peer,"remoteTaskId")).append("</code></td><td>").append(v(peer,"sends"))
            .append("</td><td>").append(v(peer,"gets")).append("</td></tr>");
        body.append("</table></div>");
        JsonNode recovery=receipt.path("recovery");
        if(recovery.path("injected").asBoolean())body.append("<p><b>故障注入：</b>HTTP 503 → 显式释放 Lease → ")
            .append(v(recovery,"mode")).append("；Epoch ").append(v(recovery,"oldLeaseEpoch")).append(" → ").append(v(recovery,"newLeaseEpoch"))
            .append("。远端 Send 仍为一次，旧 Lease 已拒绝。</p>");
        else body.append("<p>正常执行路径，无故障注入。</p>");
        body.append("</section><section><h2>根任务交付与审计</h2><dl>");
        for(String[] identity:new String[][]{{"a2aTaskId","A2A Task ID"},{"a2aContextId","A2A Context ID"},{"controlTaskId","Control Task ID"},{"deliveryId","Delivery ID"}})
            body.append("<dt>").append(identity[1]).append("</dt><dd><code>").append(v(receipt,identity[0])).append("</code></dd>");
        body.append("</dl><div class=\"result\"><code>").append(v(receipt,"result")).append("</code></div>")
            .append("<p class=\"badge\">唯一根交付 · 已显式 ACK · 他人 Trace 被拒 · 无剩余派发</p>")
            .append("<p><a href=\"receipt.json\">执行收据 JSON</a>　<a href=\"trace.json\">完整控制面 Trace JSON</a></p>")
            .append("<small>合成 PoC，非生产认证、真实 LLM/外部业务写入、跨主机故障或性能测试。</small></section></body></html>");
        return body.toString();
    }
}
