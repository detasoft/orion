package pro.deta.orion.pmd;

import net.sourceforge.pmd.lang.java.ast.ASTLocalVariableDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTResource;

/** Treats automatic resource closing as a use while preserving PMD's other local-variable checks. */
public final class UnusedLocalVariableRule
        extends net.sourceforge.pmd.lang.java.rule.bestpractices.UnusedLocalVariableRule {
    @Override
    public Object visit(ASTLocalVariableDeclaration declaration, Object data) {
        if (declaration.getParent() instanceof ASTResource) {
            return null;
        }
        return super.visit(declaration, data);
    }
}
