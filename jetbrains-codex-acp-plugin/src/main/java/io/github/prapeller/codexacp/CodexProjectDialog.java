package io.github.prapeller.codexacp;

import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.ValidationInfo;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBUI;

import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

final class CodexProjectDialog extends DialogWrapper {
    private final Project project;
    private final JBTextField name = new JBTextField();
    private final DefaultListModel<Path> sources = new DefaultListModel<>();

    CodexProjectDialog(Project project) {
        super(project);
        this.project = project;
        setTitle("New Codex Project");
        setOKButtonText("Create Project");
        init();
    }

    String projectName() {
        return name.getText().strip();
    }

    List<Path> sourceFolders() {
        return Collections.list(sources.elements());
    }

    @Override
    public JComponent getPreferredFocusedComponent() {
        return name;
    }

    @Override
    protected JComponent createCenterPanel() {
        var sourceList = new JBList<>(sources);
        var add = new JButton("Add Folders…");
        add.addActionListener(event -> {
            var descriptor = FileChooserDescriptorFactory.createMultipleFoldersDescriptor();
            for (var folder : FileChooser.chooseFiles(descriptor, project, ProjectUtil.guessProjectDir(project))) {
                if (!folder.isInLocalFileSystem() || !folder.isDirectory()) {
                    continue;
                }
                var path = folder.toNioPath().toAbsolutePath().normalize();
                if (!sources.contains(path)) {
                    sources.addElement(path);
                }
            }
        });
        var remove = new JButton("Remove");
        remove.setEnabled(false);
        sourceList.addListSelectionListener(event -> remove.setEnabled(!sourceList.isSelectionEmpty()));
        remove.addActionListener(event -> sourceList.getSelectedValuesList().forEach(sources::removeElement));

        var nameLabel = new JBLabel("Project name");
        nameLabel.setLabelFor(name);
        var nameRow = new JPanel(new BorderLayout(0, JBUI.scale(4)));
        nameRow.add(nameLabel, BorderLayout.NORTH);
        nameRow.add(name, BorderLayout.CENTER);
        var folders = new JPanel(new BorderLayout(0, JBUI.scale(4)));
        var foldersLabel = new JBLabel("Source folders");
        foldersLabel.setLabelFor(sourceList);
        folders.add(foldersLabel, BorderLayout.NORTH);
        var scroll = new JBScrollPane(sourceList);
        scroll.setPreferredSize(new Dimension(JBUI.scale(440), JBUI.scale(150)));
        folders.add(scroll, BorderLayout.CENTER);
        var buttons = new JPanel(new FlowLayout(FlowLayout.LEADING, JBUI.scale(4), 0));
        buttons.add(add);
        buttons.add(remove);
        folders.add(buttons, BorderLayout.SOUTH);
        var panel = new JPanel(new BorderLayout(0, JBUI.scale(12)));
        panel.add(nameRow, BorderLayout.NORTH);
        panel.add(folders, BorderLayout.CENTER);
        return panel;
    }

    @Override
    protected ValidationInfo doValidate() {
        if (projectName().isBlank()) {
            return new ValidationInfo("Enter a project name.", name);
        }
        if (sources.isEmpty()) {
            return new ValidationInfo("Choose at least one source folder.");
        }
        return null;
    }
}
