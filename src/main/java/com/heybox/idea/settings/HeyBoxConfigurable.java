package com.heybox.idea.settings;

import com.intellij.openapi.options.ConfigurationException;
import com.intellij.openapi.options.SearchableConfigurable;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import java.util.Objects;

/**
 * Settings > Tools > HeyBox Forum 配置页。
 *
 * <p>核心配置项“在正文与预览中显示图片”默认关闭：关闭时正文与预览都不加载/显示图片，
 * 正文图片位置改为可点击的占位条，点击显示、再次点击隐藏。
 */
public final class HeyBoxConfigurable implements SearchableConfigurable {

    private JBCheckBox showImagesCheck;
    private JBCheckBox stealthCheck;
    private JBCheckBox minimalCheck;
    private JBCheckBox notifyCheck;
    private JComboBox<String> themeCombo;
    private JBTextField proxyField;
    private JBTextField webVersionField;
    private JBLabel loginStateLabel;

    @Override
    public @NotNull String getId() {
        return "com.heybox.idea.settings";
    }

    @Override
    public @Nls(capitalization = Nls.Capitalization.Title) @NotNull String getDisplayName() {
        return "HeyBox Forum";
    }

    @Override
    public @Nullable JComponent createComponent() {
        showImagesCheck = new JBCheckBox("在正文与预览中显示图片（默认关闭）");
        showImagesCheck.setToolTipText("关闭时：帖子正文、评论图片与图片预览都不加载、不显示图片；"
                + "正文图片位置显示占位条，点击显示图片，再次点击隐藏。开启后图片按原样直接显示。");
        stealthCheck = new JBCheckBox("隐身模式：标题伪装为 README.md，并隐藏头像与点赞数");
        minimalCheck = new JBCheckBox("简约模式：列表隐藏点赞/评论等社交数据，仅显示标题");
        notifyCheck = new JBCheckBox("登录后每 3 分钟检查一次新消息并弹出提醒");

        themeCombo = new JComboBox<>(new String[]{"跟随 IDE 主题", "暗色主题", "亮色主题"});
        proxyField = new JBTextField();
        proxyField.getEmptyText().setText("例如 http://127.0.0.1:7890，留空直连");
        webVersionField = new JBTextField();
        webVersionField.getEmptyText().setText("留空由服务端协商");

        loginStateLabel = new JBLabel();
        loginStateLabel.setBorder(JBUI.Borders.emptyTop(6));

        JPanel panel = FormBuilder.createFormBuilder()
                .addComponent(new JBLabel("<html><b>图片显示</b></html>"))
                .addComponent(showImagesCheck)
                .addComponent(hint("关闭（默认）：正文与图片预览不显示图片，正文图片位置可点击切换显示/隐藏。"))
                .addVerticalGap(8)
                .addComponent(new JBLabel("<html><b>浏览与外观</b></html>"))
                .addComponent(stealthCheck)
                .addComponent(minimalCheck)
                .addLabeledComponent("界面主题：", themeCombo)
                .addVerticalGap(8)
                .addComponent(new JBLabel("<html><b>网络与提醒</b></html>"))
                .addComponent(notifyCheck)
                .addLabeledComponent("HTTP/HTTPS 代理：", proxyField)
                .addLabeledComponent("网页 API 兼容版本：", webVersionField)
                .addComponent(loginStateLabel)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        panel.setBorder(JBUI.Borders.empty(10, 6));
        reset();
        return panel;
    }

    private static JBLabel hint(String text) {
        JBLabel label = new JBLabel(text);
        label.setForeground(JBUI.CurrentTheme.ContextHelp.FOREGROUND);
        label.setBorder(JBUI.Borders.emptyLeft(24));
        return label;
    }

    @Override
    public boolean isModified() {
        HeyBoxSettings.State state = HeyBoxSettings.getInstance().getState();
        return showImagesCheck.isSelected() != state.showImages
                || stealthCheck.isSelected() != state.stealthMode
                || minimalCheck.isSelected() != state.minimalMode
                || notifyCheck.isSelected() != state.notifyEnabled
                || !Objects.equals(selectedTheme(), state.theme)
                || !Objects.equals(proxyField.getText().trim(), state.proxy == null ? "" : state.proxy)
                || !Objects.equals(webVersionField.getText().trim(), state.webVersion == null ? "" : state.webVersion);
    }

    @Override
    public void apply() throws ConfigurationException {
        String proxy = proxyField.getText().trim();
        if (!proxy.isEmpty() && !(proxy.startsWith("http://") || proxy.startsWith("https://"))) {
            throw new ConfigurationException("代理地址仅支持 http:// 或 https:// 开头，例如 http://127.0.0.1:7890");
        }
        HeyBoxSettings.State state = HeyBoxSettings.getInstance().getState();
        state.showImages = showImagesCheck.isSelected();
        state.stealthMode = stealthCheck.isSelected();
        state.minimalMode = minimalCheck.isSelected();
        state.notifyEnabled = notifyCheck.isSelected();
        state.theme = selectedTheme();
        state.proxy = proxy;
        state.webVersion = webVersionField.getText().trim();
        HeyBoxSettings.getInstance().fireChanged();
    }

    @Override
    public void reset() {
        HeyBoxSettings settings = HeyBoxSettings.getInstance();
        HeyBoxSettings.State state = settings.getState();
        if (showImagesCheck == null) return;
        showImagesCheck.setSelected(state.showImages);
        stealthCheck.setSelected(state.stealthMode);
        minimalCheck.setSelected(state.minimalMode);
        notifyCheck.setSelected(state.notifyEnabled);
        themeCombo.setSelectedIndex("dark".equals(state.theme) ? 1 : "light".equals(state.theme) ? 2 : 0);
        proxyField.setText(state.proxy == null ? "" : state.proxy);
        webVersionField.setText(state.webVersion == null ? "" : state.webVersion);
        boolean loggedIn = settings.getStoredCookie() != null;
        loginStateLabel.setText("登录状态：" + (loggedIn ? "已登录（Cookie 保存在 IDE 安全存储中）" : "未登录，请在 HeyBox 工具窗口中扫码登录"));
    }

    @Override
    public @Nullable JComponent getPreferredFocusedComponent() {
        return showImagesCheck;
    }

    private String selectedTheme() {
        int index = themeCombo.getSelectedIndex();
        return index == 1 ? "dark" : index == 2 ? "light" : "auto";
    }
}
