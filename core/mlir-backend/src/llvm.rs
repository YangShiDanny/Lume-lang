use crate::ast::*;

pub struct LlvmEmitter {
    out: String,
    tmp: u32,
    locals: Vec<(String, String)>, // (name, alloca reg)
}

impl LlvmEmitter {
    pub fn new() -> Self { Self { out: String::new(), tmp: 0, locals: Vec::new() } }

    pub fn emit_module(&mut self, m: &Module) -> String {
        for d in &m.decls {
            if let Decl::Fn(f) = d { self.emit_fn(f); }
        }
        std::mem::take(&mut self.out)
    }

    fn emit_fn(&mut self, f: &FnDecl) {
        self.locals.clear();
        let ret_ty = f.returns.first().map(|p| ty_str(&p.ty)).unwrap_or("void");
        let params = f.params.iter()
            .map(|p| format!("{} %{}", ty_str(&p.ty), p.name))
            .collect::<Vec<_>>().join(", ");
        self.out.push_str(&format!("define {} @{}({}) {{\nentry:\n", ret_ty, f.name, params));

        // 参数 alloca
        for p in &f.params {
            let slot = self.newtmp();
            self.out.push_str(&format!("  {} = alloca {}\n", slot, ty_str(&p.ty)));
            self.out.push_str(&format!("  store {} %{}, {}*\n", ty_str(&p.ty), p.name, slot));
            self.locals.push((p.name.clone(), slot));
        }

        let ret_reg = self.emit_expr(&f.body);
        match (ret_reg, f.returns.first()) {
            (Some(v), Some(r)) => {
                self.out.push_str(&format!("  ret {} {}\n", ty_str(&r.ty), v));
            }
            _ => self.out.push_str("  ret void\n"),
        }
        self.out.push_str("}\n\n");
    }

    fn emit_expr(&mut self, e: &Expr) -> Option<String> {
        match e {
            Expr::Int(n) => Some(format!("{}", n)),
            Expr::Float(f) => Some(format!("{:e}", f)),
            Expr::Bool(b) => Some(if *b { "1".into() } else { "0".into() }),
            Expr::Ident(name) => {
                let (_, slot) = self.locals.iter().rev().find(|(n, _)| n == name)?;
                let t = self.newtmp();
                self.out.push_str(&format!("  {} = load i64, i64* {}\n", t, slot));
                Some(t)
            }
            Expr::Binary { op, lhs, rhs } => {
                let l = self.emit_expr(lhs)?;
                let r = self.emit_expr(rhs)?;
                let t = self.newtmp();
                let ins = match op.as_str() {
                    "+" => "add i64", "-" => "sub i64",
                    "*" => "mul i64", "/" => "sdiv i64",
                    "%" => "srem i64",
                    "==" => "icmp eq i64", "!=" => "icmp ne i64",
                    "<" => "icmp slt i64", "<=" => "icmp sle i64",
                    ">" => "icmp sgt i64", ">=" => "icmp sge i64",
                    _ => "add i64",
                };
                self.out.push_str(&format!("  {} = {} {}, {}\n", t, ins, l, r));
                Some(t)
            }
            Expr::Call { callee, args } => {
                let name = if let Expr::Ident(n) = callee.as_ref() { n.clone() } else { return None };
                let mut vals = Vec::new();
                for a in args {
                    if let Some(v) = self.emit_expr(a) { vals.push(format!("i64 {}", v)); }
                }
                let t = self.newtmp();
                self.out.push_str(&format!("  {} = call i64 @{}({})\n", t, name, vals.join(", ")));
                Some(t)
            }
            Expr::Block { stmts, tail } => {
                let saved = self.locals.len();
                for s in stmts { self.emit_stmt(s); }
                let r = tail.as_ref().and_then(|t| self.emit_expr(t));
                self.locals.truncate(saved);
                r
            }
            _ => None,
        }
    }

    fn emit_stmt(&mut self, s: &Stmt) {
        match s {
            Stmt::Binding { name, value, .. } => {
                if let Some(v) = self.emit_expr(value) {
                    let slot = self.newtmp();
                    self.out.push_str(&format!("  {} = alloca i64\n", slot));
                    self.out.push_str(&format!("  store i64 {}, i64* {}\n", v, slot));
                    self.locals.push((name.clone(), slot));
                }
            }
            Stmt::Expr(e) => { self.emit_expr(e); }
        }
    }

    fn newtmp(&mut self) -> String {
        let s = format!("%t{}", self.tmp);
        self.tmp += 1;
        s
    }
}