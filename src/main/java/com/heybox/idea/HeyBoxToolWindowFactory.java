package com.heybox.idea;

import com.heybox.idea.core.HeyBoxService;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.jcef.JBCefApp;
import org.jetbrains.annotations.NotNull;

import javax.swing.JPanel;
import javax.swing.SwingConstants;
import java.awt.BorderLayout;

/** 注册侧边栏 HeyBox 工具窗口。 */
public final class HeyBoxToolWindowFactory implements ToolWindowFactory {

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        if (!JBCefApp.isSupported()) {
            JBLabel label = new JBLabel(
                    "<html><body style='padding:12px'>当前 IDE 环境不支持内嵌浏览器 (JCEF)，无法显示 HeyBox 界面。<br>请确认启动参数未禁用 JCEF 后重启 IDE。</body></html>",
                    SwingConstants.CENTER);
            toolWindow.getContentManager().addContent(ContentFactory.getInstance().createContent(label, "", false));
            return;
        }
        Content content = ContentFactory.getInstance().createContent(new JPanel(new BorderLayout()), "", false);
        HeyBoxService service = ApplicationManager.getApplication().getService(HeyBoxService.class);
        HeyBoxPanel panel = new HeyBoxPanel(project, toolWindow, content, service);
        content.setComponent(panel.getComponent());
        content.setDisposer(panel);
        toolWindow.getContentManager().addContent(content);
    }
}
