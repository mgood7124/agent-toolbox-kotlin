package com.mcp

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.mcp.core.skill.MarkdownSkill
import com.mcp.core.skill.SkillRepository
import com.mcp.core.skill.SkillPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SkillManagementFragment : Fragment(R.layout.fragment_skill_management) {

    companion object {
        const val PREF_SKILL_ENABLED = SkillPreferences.PREF_SKILL_ENABLED
        fun isSkillEnabled(ctx: Context, name: String): Boolean =
            SkillPreferences.isEnabled(ctx, name)
        fun setSkillEnabled(ctx: Context, name: String, enabled: Boolean) =
            SkillPreferences.setEnabled(ctx, name, enabled)
    }

    // ⚠️ 不用 Fragment 级自建 scope（onDestroyView cancel 后永久死，视图重建后导入不再执行）。
    //    这里用 Fragment 的 lifecycleScope（随 Fragment 销毁取消）：导入动作不该因视图短暂销毁而丢。
    private val safPicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) lifecycleScope.launch { importFromUri(uri) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 补安全区：顶栏避开状态栏；抽屉导航模式下让出系统导航栏。
        // 本页是叠加在 nav_host 上的原生子页，不在 MainActivity 的工具栏白名单里，
        // 全局 padding 也管不到它，必须自己处理（见 NativePageInsets 注释）。
        NativePageInsets.apply(view)
        refresh()
        view.findViewById<MaterialButton>(R.id.btnSkillBack).setOnClickListener { parentFragmentManager.popBackStack() }
        view.findViewById<MaterialButton>(R.id.btnSkillAdd).setOnClickListener { safPicker.launch(null) }
    }

    private fun refresh() {
        val ctx = requireContext()
        // 刷新列表时同步重扫一次，让手动移动到 files/skills 的技能也能注册脚本工具
        com.mcp.composition.ToolRuntimeHolder.rescanSkills()
        val repo = SkillRepository(ctx).also { it.discover() }
        val allSkills = repo.allSkills()
        val userNames = File(ctx.filesDir, "skills")
            .let { d -> if (d.isDirectory()) d.listFiles { f -> f.isDirectory }?.map { it.name }?.toSet() ?: emptySet() else emptySet() }

        val rv = requireView().findViewById<RecyclerView>(R.id.rvSkills)
        val tvEmpty = requireView().findViewById<TextView>(R.id.tvSkillEmpty)
        if (allSkills.isEmpty()) { tvEmpty.visibility = View.VISIBLE }
        else {
            tvEmpty.visibility = View.GONE
            rv.adapter = SkillAdapter(allSkills, userNames, ctx, parentFragmentManager,
                onDelete = { name -> deleteSkill(name) }
            )
        }
    }

    private suspend fun importFromUri(treeUri: Uri) {
        val ctx = requireContext()
        val rootDoc = DocumentFile.fromTreeUri(ctx, treeUri) ?: run {
            Toast.makeText(ctx, "无法访问选择的目录", Toast.LENGTH_SHORT).show(); return
        }
        val dirName = rootDoc.name ?: "imported_skill"
        val (mdFiles, fileList) = withContext(Dispatchers.IO) {
            val files = rootDoc.listFiles().toList()
            val mds = files.filter { it.name?.endsWith(".md") == true && it.isFile }
            Pair(mds, files)
        }
        if (mdFiles.isEmpty()) {
            Toast.makeText(ctx, "所选目录中没有 .md 文件，无法导入技能", Toast.LENGTH_LONG).show()
            return
        }
        val (copiedCount, targetDir) = withContext(Dispatchers.IO) {
            val dir = File(ctx.filesDir, "skills/$dirName")
            if (dir.exists()) { return@withContext Pair(0, dir) }
            dir.mkdirs()
            var count = 0
            // 递归复制整个技能目录：不仅顶层 .md / skill.json，还包括 scripts/ 等子目录。
            // 否则脚本工具（skill_<名>_<脚本>）因找不到脚本文件而无法注册/执行。
            fun copyDir(source: DocumentFile, dest: File) {
                for (doc in source.listFiles()) {
                    if (doc.isFile) {
                        val name = doc.name ?: continue
                        try {
                            ctx.contentResolver.openInputStream(doc.uri)?.use { input ->
                                File(dest, name).outputStream().use { out -> input.copyTo(out) }
                            }
                            count++
                        } catch (_: Exception) { }
                    } else if (doc.isDirectory) {
                        val sub = File(dest, doc.name ?: continue)
                        sub.mkdirs()
                        copyDir(doc, sub)
                    }
                }
            }
            copyDir(rootDoc, dir)
            val metaFile = File(dir, "skill.json")
            if (!metaFile.exists()) {
                val desc = mdFiles.firstOrNull()?.let { getFileDescription(it.name ?: "") } ?: ""
                metaFile.writeText("""{"name":"$dirName","description":"$desc","version":"1.0.0"}""")
            }
            // 新导入的技能默认启用。
            //
            // 偏好键必须用**技能名**（skill.json 的 name）而不是目录名：两者允许不同
            // （如 github-actions-skill ↔ github-actions）。按目录名写，reloadAll 按技能名
            // 读不到，导入完成却仍是禁用态 —— 表现为「明明启用了，打开一看是没启用」。
            // 上面的 skill.json 只在缺失时才补写，故这里必须重新解析一次真实名字。
            val declaredName = runCatching {
                org.json.JSONObject(metaFile.readText()).optString("name", dirName)
            }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: dirName
            setSkillEnabled(ctx, declaredName, true)
            Pair(count, dir)
        }
        if (copiedCount == 0) return
        Toast.makeText(ctx, "已导入技能「$dirName」（${copiedCount} 个文件，${mdFiles.size} 个 .md）", Toast.LENGTH_LONG).show()
        // 导入后重扫并注册脚本工具（否则 skill_<名>_<脚本> 不会出现在工具清单里）
        com.mcp.composition.ToolRuntimeHolder.rescanSkills()
        refresh()
    }

    private fun getFileDescription(fileName: String): String =
        fileName.removeSuffix(".md").replace("_", " ").replace("-", " ").trim()

    private fun deleteSkill(name: String) {
        val ctx = requireContext()
        MaterialDialogs.confirmDestructive(
            context = ctx,
            title = "删除技能",
            message = "将删除「" + name + "」及其全部文件，并注销对应脚本工具。此操作不可恢复。",
            confirmText = "删除",
        ) {
            File(ctx.filesDir, "skills/$name").deleteRecursively()
            // 开关记录直接删掉而不是置 false：技能目录已不存在，这条键再没人读，
            // 留着只会在同名技能重装时静默继承「已启用」的旧状态。
            SkillPreferences.remove(ctx, name)
            // 删除后注销对应脚本工具
            com.mcp.composition.ToolRuntimeHolder.rescanSkills()
            Toast.makeText(ctx, "已删除", Toast.LENGTH_SHORT).show()
            refresh()
        }
    }

}

private class SkillAdapter(
    private val items: List<MarkdownSkill>,
    private val userNames: Set<String>,
    private val ctx: android.content.Context,
    private val fragmentManager: androidx.fragment.app.FragmentManager,
    private val onDelete: (String) -> Unit
) : RecyclerView.Adapter<SkillVH>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SkillVH =
        SkillVH(LayoutInflater.from(parent.context).inflate(R.layout.item_skill, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: SkillVH, position: Int) {
        val skill = items[position]
        val isUser = userNames.contains(skill.name)
        holder.tvName.text = skill.name
        holder.tvVersion.text = "v" + skill.version
        holder.tvSource.text = if (isUser) "● 用户导入" else "● 内置（只读）"
        holder.tvSource.setTextColor(
            if (isUser) ctx.getColor(android.R.color.holo_green_dark)
            else ctx.getColor(android.R.color.darker_gray)
        )
        // 描述优先取 skill.json 的 description；为空则用文件名兜底
        val desc = skill.description.ifBlank { "" }
        holder.tvDesc.text = desc
        holder.tvDesc.visibility = if (desc.isBlank()) View.GONE else View.VISIBLE
        holder.tvFiles.text = skill.files.joinToString("　")
        holder.tvFiles.visibility = if (skill.files.isNotEmpty()) View.VISIBLE else View.GONE

        // 启用/禁用滑块。
        //
        // ⚠️ 顺序不能换：必须先摘掉旧监听再设 isChecked。RecyclerView 会复用条目，
        // 上一条技能绑在同一个 holder 上；若先 setChecked 再挂新监听，值变化时会把
        // **上一条技能**的开关状态写进 prefs（监听闭包捕获的是上一次的 skill），
        // 表现为「开了 A，结果 B 被关掉 / A 怎么都开不起来」。
        val isEnabled = SkillManagementFragment.isSkillEnabled(ctx, skill.name)
        holder.switchEnabled.setOnCheckedChangeListener(null)
        holder.switchEnabled.isChecked = isEnabled
        holder.switchEnabled.setOnCheckedChangeListener { _, checked ->
            // 必须经 ToolRuntimeHolder：它同时落盘 + 更新内存 def.enabled +
            // 注册/注销该技能的脚本工具。直接写 SkillPreferences 只落盘，运行态不动，
            // 表现为「开关显示已启用，但 skill_list 仍报 enabled:false、脚本工具也调不到」。
            if (!com.mcp.composition.ToolRuntimeHolder.setSkillEnabled(ctx, skill.name, checked)) {
                // 运行态里没有这个技能（列表与 SkillManager 的技能集对不上）：
                // 回滚开关，别让界面显示一个并未生效的状态。
                holder.switchEnabled.setOnCheckedChangeListener(null)
                holder.switchEnabled.isChecked = !checked
                Toast.makeText(ctx, "技能未加载：${skill.name}", Toast.LENGTH_SHORT).show()
            }
        }

        holder.btnView.setOnClickListener {
            // 用 Markdown 渲染器替代裸文本弹窗：标题/列表/表格/代码块正常呈现，
            // 且视觉与应用的 Material3 风格一致。
            MarkdownViewerDialog.newInstance(
                title = skill.name,
                version = skill.version,
                subtitle = skill.files.joinToString("　"),
                content = skill.content,
            ).show(fragmentManager, "SKILL_VIEWER")
        }
        if (isUser) {
            holder.btnDelete.visibility = View.VISIBLE
            holder.btnDelete.setOnClickListener { onDelete(skill.name) }
        } else {
            holder.btnDelete.visibility = View.GONE
        }
    }
}

private class SkillVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
    val tvName: TextView = itemView.findViewById(R.id.tvSkillName)
    val tvVersion: TextView = itemView.findViewById(R.id.tvSkillVersion)
    val tvSource: TextView = itemView.findViewById(R.id.tvSkillSource)
    val tvDesc: TextView = itemView.findViewById(R.id.tvSkillDesc)
    val tvFiles: TextView = itemView.findViewById(R.id.tvSkillFiles)
    val switchEnabled: MaterialSwitch = itemView.findViewById(R.id.switchSkillEnabled)
    val btnView: MaterialButton = itemView.findViewById(R.id.btnSkillView)
    val btnDelete: MaterialButton = itemView.findViewById(R.id.btnSkillDelete)
}