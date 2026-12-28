/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.api.master.inspection;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Node;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

/** Attribute sources with the JDK compiler. No class files are generated, including for negative fixtures. */
final class RoleStateScan extends TreePathScanner<Void, String> {

    static final String API = "com.datasophon.api.";
    static final String SERVICE = API + "service.ClusterServiceRoleInstanceService";
    static final String MAPPER = "com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper";
    static final String CHAIN = "com.baomidou.mybatisplus.extension.conditions.update.ChainUpdate";
    static final String DB = "com.baomidou.mybatisplus.extension.toolkit.Db";
    static final String CLIENT = API + "grpc.WorkerCommandClient";
    static final String ADAPTER = API + "master.transport.GrpcWorkerCallAdapter";
    static final String TABLE = "t_ddh_cluster_service_role_instance";
    static final String INSPECTION = API + "master.inspection.";

    private static final Set<String> ROLE_METHODS = Set.of("reserveProbe", "recordObservation", "decommissionNode", "reomveRoleInstance");
    private static final Set<String> HELPERS = Set.of(
            API + "utils.ServiceCommandUtils#saveServiceInstallInfo", API + "utils.ServiceCommandUtils#updateServiceRoleState",
            API + "utils.ServiceAlertUtils#saveAlert", API + "utils.ServiceAlertUtils#recoverAlert");
    private static final Pattern DML = Pattern.compile(
            "(?i)\\b(update|insert(?:\\s+ignore)?\\s+into|replace\\s+into|delete\\s+from|merge\\s+into)\\s+(?:\\w+\\s*\\.\\s*)?"
                    + TABLE + "\\b");

    final Set<String> clientViolations = new LinkedHashSet<>();
    final List<String> writes = new ArrayList<>();
    final List<String> cycles = new ArrayList<>();

    private final Map<String, Set<String>> graph = new HashMap<>();
    private final Map<String, Set<String>> implementations = new HashMap<>();
    private final Trees trees;
    private final Elements elements;
    private final Types types;
    private final TypeMirror entity;
    private final TypeMirror repository;
    private final TypeMirror mapper;
    private final TypeMirror chain;

    private RoleStateScan(JavacTask task) {
        trees = Trees.instance(task);
        elements = task.getElements();
        types = task.getTypes();
        entity = elements.getTypeElement("com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity").asType();
        repository = roleType("com.baomidou.mybatisplus.extension.repository.IRepository");
        mapper = roleType("com.baomidou.mybatisplus.core.mapper.BaseMapper");
        chain = roleType(CHAIN);
    }

    private TypeMirror roleType(String name) {
        return types.getDeclaredType(elements.getTypeElement(name), entity);
    }

    static RoleStateScan read(Path root) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (
                var files = Files.walk(root);
                var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            var inputs = files.filter(Files::isRegularFile).sorted().toList();
            var java = inputs.stream().filter(file -> file.toString().endsWith(".java")).toList();
            // Same processor and model as the module build. Never silently analyze unresolved symbols.
            var task = (JavacTask) compiler.getTask(null, manager, diagnostics,
                    List.of("-processor", "lombok.launch.AnnotationProcessorHider$AnnotationProcessor"),
                    null, manager.getJavaFileObjectsFromPaths(java));
            var units = task.parse();
            task.analyze();
            var errors = diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList();
            if (!errors.isEmpty()) {
                throw new AssertionError(errors.toString());
            }
            var scan = new RoleStateScan(task);
            units.forEach(unit -> scan.scan(unit, null));
            for (Path file : inputs) {
                String path = root.relativize(file).toString().replace('\\', '/');
                if (path.endsWith(".xml")) {
                    scan.mapperXml(path, file);
                } else if (path.endsWith(".sql")) {
                    scan.sql(path, Files.readString(file));
                }
            }
            scan.checkCycles();
            return scan;
        }
    }

    @Override
    public Void visitClass(ClassTree tree, String ignored) {
        var type = (TypeElement) trees.getElement(getCurrentPath());
        String name = elements.getBinaryName(type).toString();
        graph.computeIfAbsent(component(name), key -> new LinkedHashSet<>());
        for (var contract : type.getInterfaces()) {
            implementations.computeIfAbsent(types.erasure(contract).toString(), key -> new LinkedHashSet<>()).add(component(name));
        }
        return super.visitClass(tree, name);
    }

    @Override
    public Void visitMethod(MethodTree tree, String owner) {
        return super.visitMethod(tree, owner + "#" + tree.getName());
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree tree, String source) {
        var select = tree.getMethodSelect();
        var selected = new TreePath(getCurrentPath(), select);
        TreePath receiver = select instanceof MemberSelectTree member
                ? new TreePath(selected, member.getExpression())
                : null;
        call(source, receiver);
        return super.visitMethodInvocation(tree, source);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree tree, String source) {
        call(source, new TreePath(getCurrentPath(), tree.getQualifierExpression()));
        return super.visitMemberReference(tree, source);
    }

    private void call(String source, TreePath receiver) {
        if (!(trees.getElement(getCurrentPath()) instanceof ExecutableElement method)) {
            return;
        }
        String name = method.getSimpleName().toString();
        String target = method.getEnclosingElement() + "#" + name;
        if (HELPERS.contains(target)) {
            writes.add(source + " -> " + target);
        } else if (ROLE_METHODS.contains(name) || name.startsWith("save") || name.startsWith("insert")
                || name.startsWith("update") || name.startsWith("delete") || name.startsWith("remove")) {
            if (getCurrentPath().getLeaf() instanceof MethodInvocationTree invocation) {
                // update() can create a builder. Only the terminal update/remove writes a row.
                if (types.isSubtype(trees.getTypeMirror(getCurrentPath()), chain)) {
                    return;
                }
                if (method.getEnclosingElement().toString().equals(DB)) {
                    var signature = (ExecutableType) trees.getTypeMirror(new TreePath(getCurrentPath(), invocation.getMethodSelect()));
                    if (signature.getParameterTypes().stream().anyMatch(this::containsRole)) {
                        writes.add(source + " -> " + target);
                    }
                    return;
                }
            }
            // Unqualified calls use the enclosing class, including BaseMapper default methods.
            if (receiver == null) {
                receiver = getCurrentPath();
                while (!(receiver.getLeaf() instanceof ClassTree)) {
                    receiver = receiver.getParentPath();
                }
            }
            TypeMirror type = trees.getTypeMirror(receiver);
            if (types.isSubtype(type, repository)) {
                writes.add(source + " -> " + SERVICE + "#" + name);
            } else if (types.isSubtype(type, mapper)) {
                writes.add(source + " -> " + MAPPER + "#" + name);
            } else if (types.isSubtype(type, chain)) {
                writes.add(source + " -> " + CHAIN + "#" + name);
            }
        }
    }

    private boolean containsRole(TypeMirror type) {
        return types.isSameType(type, entity)
                || type instanceof DeclaredType declared && declared.getTypeArguments().stream().anyMatch(this::containsRole);
    }

    @Override
    public Void visitIdentifier(IdentifierTree tree, String source) {
        dependency(source);
        return super.visitIdentifier(tree, source);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree tree, String source) {
        dependency(source);
        return super.visitMemberSelect(tree, source);
    }

    private void dependency(String source) {
        if (source == null) {
            return; // Imports and package declarations are not dependencies.
        }
        Element symbol = trees.getElement(getCurrentPath());
        if (symbol == null) {
            return;
        }
        Element owner = symbol instanceof TypeElement ? symbol : symbol.getEnclosingElement();
        if (owner instanceof TypeElement type) {
            String target = component(elements.getBinaryName(type).toString());
            String from = component(source);
            if (!from.equals(target)) {
                graph.get(from).add(target);
                if (target.equals(CLIENT) && !from.equals(ADAPTER)) {
                    clientViolations.add(from + " -> " + target);
                }
            }
        }
    }

    // Collapse nested records and anonymous classes into their component, but not into its write permits.
    private static String component(String name) {
        int end = name.indexOf('$');
        if (end == -1) {
            end = name.indexOf('#');
        }
        return end < 0 ? name : name.substring(0, end);
    }

    private void checkCycles() {
        // An injected API can lead back through its implementation. Expand the consumer's edge,
        // not the interface itself (which would manufacture cycles for every "implements").
        graph.forEach((from, edges) -> {
            edges.retainAll(graph.keySet());
            for (String target : List.copyOf(edges)) {
                var providers = implementations.getOrDefault(target, Set.of());
                if (!providers.contains(from)) {
                    edges.addAll(providers);
                }
            }
        });
        for (String root : graph.keySet()) {
            if (root.startsWith(INSPECTION) || root.equals(API + "master.service.ServiceRoleStatusCheckService")
                    || root.equals(API + "master.MasterScheduledService") || root.equals(API + "master.InspectionDispatcher")) {
                findReturnPath(root);
            }
        }
    }

    // Traverse other domains, but only report a cycle containing an inspection component.
    private void findReturnPath(String root) {
        var queue = new ArrayDeque<List<String>>();
        var visited = new HashSet<String>();
        queue.add(List.of(root));
        while (!queue.isEmpty()) {
            var path = queue.remove();
            for (String next : graph.getOrDefault(path.getLast(), Set.of())) {
                boolean packageReturn = root.startsWith(INSPECTION) && !path.getLast().startsWith(INSPECTION)
                        && next.startsWith(INSPECTION);
                if (next.equals(root) || packageReturn) {
                    cycles.add(String.join(" -> ", path) + " -> " + next);
                    return;
                }
                if (visited.add(next)) {
                    var extended = new ArrayList<>(path);
                    extended.add(next);
                    queue.add(extended);
                }
            }
        }
    }

    @Override
    public Void visitLiteral(LiteralTree tree, String source) {
        if (tree.getValue() instanceof String value) {
            sql(source, value);
        }
        return super.visitLiteral(tree, source);
    }

    @Override
    public Void visitBinary(BinaryTree tree, String source) {
        if (tree.getKind() == Tree.Kind.PLUS) {
            String value = constant(getCurrentPath());
            if (value != null) {
                sql(source, value);
                return null; // Count the folded statement once.
            }
        }
        return super.visitBinary(tree, source);
    }

    private String constant(TreePath path) {
        if (path.getLeaf() instanceof BinaryTree binary && binary.getKind() == Tree.Kind.PLUS) {
            String left = constant(new TreePath(path, binary.getLeftOperand()));
            String right = constant(new TreePath(path, binary.getRightOperand()));
            return left != null && right != null ? left + right : null;
        }
        if (path.getLeaf() instanceof LiteralTree literal && literal.getValue() instanceof String value) {
            return value;
        }
        return trees.getElement(path) instanceof VariableElement variable && variable.getConstantValue() instanceof String value
                ? value
                : null;
    }

    private void mapperXml(String path, Path file) throws Exception {
        var factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        var root = factory.newDocumentBuilder().parse(file.toFile()).getDocumentElement();
        if (root.getNodeName().equals("mapper")) {
            // Keep text on either side of dynamic tags separate, including an inline <set>.
            var fragments = new HashMap<String, String>();
            var definitions = root.getElementsByTagName("sql");
            for (int i = 0; i < definitions.getLength(); i++) {
                var fragment = (org.w3c.dom.Element) definitions.item(i);
                fragments.put(fragment.getAttribute("id"), fragment.getTextContent());
            }
            for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof org.w3c.dom.Element statement) {
                    sql(path + "#" + statement.getAttribute("id"), sqlText(statement, fragments));
                }
            }
        }
    }

    private static String sqlText(Node node, Map<String, String> fragments) {
        if (node instanceof org.w3c.dom.Element element && element.getTagName().equals("include")) {
            return fragments.getOrDefault(element.getAttribute("refid"), "");
        }
        if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE) {
            return node.getNodeValue();
        }
        var text = new StringBuilder();
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            text.append(' ').append(sqlText(child, fragments));
        }
        return text.toString();
    }

    private void sql(String source, String text) {
        if (!text.toLowerCase(Locale.ROOT).contains(TABLE)) {
            return;
        }
        var matcher = DML.matcher(text.replaceAll("(?s)/\\*.*?\\*/|--[^\\r\\n]*", " ").replaceAll("[`\"]", ""));
        while (matcher.find()) {
            writes.add(source + " -> " + matcher.group(1).toUpperCase(Locale.ROOT) + " " + TABLE);
        }
    }
}
