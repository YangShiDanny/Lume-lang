use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum Type {
    I32, I64, F32, F64, Bool, Str, Unit,
    Ptr(Box<Type>),
    Named(String, Vec<Type>),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Param { pub name: String, pub ty: Type }

#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum Expr {
    Int(i64), Float(f64), Bool(bool), Str(String),
    Ident(String),
    Binary { op: String, lhs: Box<Expr>, rhs: Box<Expr> },
    Unary { op: String, operand: Box<Expr> },
    Call { callee: Box<Expr>, args: Vec<Expr> },
    Block { stmts: Vec<Stmt>, tail: Option<Box<Expr>> },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum Stmt {
    Binding { name: String, mutable: bool, ty: Option<Type>, value: Expr },
    Expr(Expr),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FnDecl {
    pub name: String,
    pub params: Vec<Param>,
    pub returns: Vec<Param>,
    pub body: Expr,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum Decl {
    Fn(FnDecl),
    Struct { name: String, fields: Vec<Param> },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Module { pub decls: Vec<Decl> }

pub fn ty_str(ty: &Type) -> &'static str {
    match ty {
        Type::I32 => "i32", Type::I64 => "i64",
        Type::F32 => "float", Type::F64 => "double",
        Type::Bool => "i1", Type::Unit => "void",
        _ => "i64",
    }
}